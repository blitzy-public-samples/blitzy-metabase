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
 *      compat jar carries, reading that manifest from its OWN code source so classpath order cannot
 *      decide which coordinate is loaded;
 *   4. validates that jar exactly once per JVM before anything loads from it, and takes a private
 *      copy of it where a concurrent publisher could otherwise replace it mid-read. A jar that is
 *      present but unreadable is reported as corruption naming the failing entry, rather than being
 *      left to present as "no provider" three frames later;
 *   5. refuses to load an artifact that is not the one this build produced -- its SHA-256 must match
 *      the digest the compat jar records, and its own SPI descriptor must name the recorded provider
 *      class, checked as inert zip text so a rogue provider is never loaded (QA finding S7-1). See
 *      "THE TRUST MODEL, IN FULL" below for what that protects and, explicitly, what it does not.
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
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.Enumeration
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

/**
 * The located artifact is readable, structurally sound and CRC-clean, and is NOT the artifact this
 * build produced -- or its identity cannot be established at all.
 *
 * ### Why this is a type of its own and not another [ModuleArtifactCorruptException]
 *
 * The two say different things to an operator and are handled differently by [ModuleArtifactLocator].
 * Corruption is a damaged write, and the one shape of it that a publication in flight produces is
 * retried a bounded number of times because a second read genuinely fixes it. An untrusted artifact
 * is a file whose bytes are intact and WRONG: re-reading it produces the same wrong bytes, so it is
 * never retried, and the mount fails immediately with the digests named. Collapsing the two would
 * mean either retrying a tamper (delaying the report by seconds and logging it as a "publication in
 * flight", which is precisely the wrong diagnosis) or losing the retry that keeps a cold first
 * publication from failing a mount.
 *
 * Raised for four distinct conditions, each named explicitly in the message:
 *
 *  1. the artifact's SHA-256 is not the digest `metabase/compat/module-digests.properties` records;
 *  2. the artifact's own `META-INF/services/metabase.compat.ModuleHandler` names a provider class
 *     other than the one `metabase/compat/modules.properties` records -- caught by READING the
 *     descriptor text out of the zip, so the class named there is never loaded and its static
 *     initialiser never runs;
 *  3. no digest or no expected provider is recorded for the module key being loaded (fail closed:
 *     an unpinned module is exactly the state QA exploited, so it is refused rather than trusted);
 *  4. the trust manifests themselves are ambiguous -- several copies are visible on the classpath
 *     and none of them can be attributed to this class's own code source.
 *
 * An `IllegalStateException` subclass for the same reason as the other two: the request path's
 * ordinary unchecked-exception handling reports it without special-casing, and `RingEntryPoint`
 * re-throws it unchanged rather than translating it into a 500 with no cause.
 */
class ModuleArtifactUntrustedException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

// =================================================================================================
// Artifact trust (QA finding S7-1)
// =================================================================================================

/*
 * THE TRUST MODEL, IN FULL -- WHAT IT PROTECTS AND WHAT IT DOES NOT
 * -------------------------------------------------------------------------------------------------
 * QA replaced the shaded module artifact with a structurally valid, CRC-clean archive of its own --
 * at the same GAV in the local Maven repository, as the ordinary embedded classpath resource, and as
 * the nested `META-INF/metabase-modules/bookmarks-<version>.jar` inside a real release uberjar -- and
 * additionally redirected the coordinate by placing a second `metabase/compat/modules.properties`
 * earlier on the classpath. Every one of those was accepted: `ServiceLoader` instantiated whatever
 * provider the replacement declared, `RingEntryPoint` mounted it at `/bookmark`, and the tampered
 * release answered HTTP 418 from `qa.tamper.UnexpectedProvider`. Static initialiser, constructor,
 * `routePrefix`, `operations`, `init` and `handle` all ran. That is arbitrary code execution under
 * the Metabase service account, before any legitimate module logic.
 *
 * The control that was missing is IDENTITY. "Present, readable and CRC-clean" says a great deal
 * about whether a write completed and nothing at all about WHOSE bytes arrived, and the CRCs in a
 * zip are the attacker's own -- a repack recomputes them. So the compat jar now carries, as
 * generated resources (`backend/clojure-compat/build.gradle.kts`, `GenerateModulesProperties` and
 * `GenerateModuleDigests`), the two facts needed to answer it:
 *
 *   * `metabase/compat/modules.properties`       -- `<key>=<GAV>` and `<key>.provider=<class>`
 *   * `metabase/compat/module-digests.properties` -- `<key>.sha256=<hex>`
 *
 * and refuses to load any artifact that does not match both, fail-closed when either is unrecorded.
 *
 * WHAT THIS CLOSES
 *   * same-GAV replacement in the local Maven repository -- the digest is computed over the private
 *     copy actually about to be loaded, after the TOCTOU-closing copy, so the bytes checked are the
 *     bytes used;
 *   * replacement of the ordinary embedded classpath resource -- same check, same place;
 *   * replacement of the nested module jar inside a release uberjar -- same check, and `bin/build.sh`
 *     additionally verifies the digest at EMBED time so a tampered release is refused before it is
 *     built rather than only when it boots;
 *   * coordinate redirect by a shadow `modules.properties` -- the manifests are read from THIS
 *     class's own code source, and every other visible copy is ignored and named in a WARNING;
 *     where ownership cannot be decided the load fails rather than guessing;
 *   * a rogue provider inside an otherwise-legitimate-looking artifact -- the descriptor's TEXT is
 *     compared against the recorded provider class while it is still inert data in a zip entry, so
 *     a mismatching class is refused before any classloader is handed the artifact.
 *
 * WHAT IT DOES NOT PROTECT AGAINST -- stated plainly, because a trust anchor that is oversold is
 * worse than none
 *   * An attacker who can rewrite THE COMPAT JAR ITSELF defeats all of it: the expected digest and
 *     the expected provider travel inside that jar, so rewriting it rewrites the expectation. The
 *     same is true of the release uberjar, into which the compat jar's contents are merged -- there
 *     the module artifact and the manifests that pin it live in one file, and an attacker with write
 *     access to that file can adjust both consistently.
 *   * It is a CHECKSUM, not a signature. There is no key, so nothing here proves WHO produced the
 *     bytes; it proves only that they are the bytes the build that produced these manifests saw.
 *     The mitigation S7-1 asks for at that outer layer is the `<uberjar>.sha256` file `bin/build.sh`
 *     now writes next to the release artifact, which lets whoever distributes or deploys it detect
 *     modification out of band. Signing the release (and verifying the signature at boot) is the
 *     strictly stronger control and is deliberately out of this checkpoint's scope -- it needs a key
 *     custody decision that is not this pilot's to make.
 *   * It says nothing about the CONTENT of a legitimate artifact. A malicious dependency shaded into
 *     a correctly-digested module jar is a supply-chain question answered by the dependency audit,
 *     not by this file.
 *   * It does not pin the artifacts on the PARENT classpath. Only the module artifact this loader is
 *     about to open is checked; tools.deps resolves the rest.
 *
 * A NOTE ON REPRODUCIBILITY, because it changes an operator's mental model. The backend jars are not
 * byte-reproducible (no `preserveFileTimestamps=false` in any backend build script -- and note the
 * EDITING NOTE at the top of this file: a glob is written without its trailing star here, because
 * Kotlin block comments nest and a slash-star sequence would open one), so
 * the recorded digest identifies the artifact ONE build produced, not "any build of these sources".
 * The compat jar and the module jar it pins must therefore come from the same publication run --
 * which is what every supported entry point already does: `bb backend-publish` /
 * `./gradlew publishToMavenLocal` publishes both, and `:module-verification:test` depends on both
 * publish tasks. Every mismatch message says "republish BOTH" for that reason.
 */

/**
 * The two facts the compat artifact records about one module it hosts: which class that module's
 * artifact may declare as its `ModuleHandler`, and the SHA-256 the artifact's bytes must have.
 *
 * A value type on purpose. Passing the pair around as one object is what makes it impossible to
 * check one and forget the other: [ModuleArtifactLocator.validateArtifact] takes a `ModuleTrust` and
 * cannot be called without one.
 */
internal class ModuleTrust(
    /** Manifest key -- the route prefix with its leading slash stripped, e.g. `bookmark`. */
    val key: String,
    /**
     * Exactly the provider classes the artifact's own SPI descriptor may declare, in order.
     *
     * A LIST rather than a single name, and the production case is a singleton: the generator records
     * one `<key>.provider` per module, read out of that module's committed descriptor, so a shipped
     * artifact declaring anything but that one class is refused. The list shape exists because the SPI
     * itself permits several handlers in one artifact and `clojure-compat`'s own suites publish such
     * artifacts to test `RingEntryPoint`'s ambiguity handling -- so the trust record has to be able to
     * describe what it is trusting, rather than forcing those cases to be refused one layer too early
     * and testing the wrong thing.
     */
    val expectedProviders: List<String>,
    /** Lower-case hex SHA-256 of the shaded artifact, as the generated digest manifest records it. */
    val expectedSha256: String,
)

/**
 * The trust source for a module key, and the ONE seam through which `clojure-compat`'s own test
 * suites can substitute it.
 *
 * ### Why a substitution point has to exist
 *
 * `RingEntryPointTest` and `ModuleClassLoaderTest` drive the real locator, the real validation and
 * the real mount against SYNTHETIC artifacts they build and publish at the real registered
 * coordinate -- around thirty tests do, and that is the point: they exercise the production path
 * rather than a mock of it. Those artifacts are not the shaded bookmarks jar and must not be, because
 * `clojure-compat` must not depend on the module it hosts (AAP 0.4.1, and the one-seam rule of AAP
 * 0.2.4). With the production manifests as the only trust source, every one of those tests would be
 * refused by the very check this file adds -- so the choice is a substitution point or no test
 * coverage of the code path that mounts a module.
 *
 * ### Why substituting it is safe
 *
 *  * `internal` is a Kotlin MODULE visibility, and "module" here means one Kotlin compilation. Only
 *    `:clojure-compat`'s own `main` and `test` compilations can see this object (the Kotlin plugin
 *    compiles the test source set as a friend of main). `:bookmarks` cannot -- it has no Clojure and
 *    no compat internals, and `backend/build.gradle.kts`'s bytecode constant-pool gate fails its
 *    build on any `metabase.compat.*` reference outside the eight SPI types. `:module-verification`
 *    cannot either: it is a separate Gradle project, so `internal` is not visible to it, which is
 *    exactly why the packaging gate that runs against the REAL shaded artifact keeps exercising the
 *    REAL manifests. The strongest test of this control therefore cannot use the override at all.
 *  * There is no public, reflective or property-driven way in. No `@JvmStatic`, no system property,
 *    no service lookup: production code never calls [install] and there is nothing an operator or an
 *    attacker could set to make it call it.
 *  * When an override IS installed it is AUTHORITATIVE, never a fallback. A key it does not carry is
 *    refused exactly as an unrecorded key is refused in production, so a test cannot accidentally
 *    weaken the check into "trust anything I did not mention".
 *
 * Installing or clearing also drops [ModuleArtifactLocator]'s validation cache, so a test that
 * changes what is trusted cannot be answered from a verdict reached under the previous trust.
 */
internal object ModuleTrustAnchor {

    /** Installed trust, or `null` in production and in any test that has not asked for one. */
    @Volatile
    private var installed: Map<String, ModuleTrust>? = null

    /** The installed override, or `null` when the generated manifests are the trust source. */
    internal fun installedTrust(): Map<String, ModuleTrust>? = installed

    /**
     * Makes [entries] the sole trust source, keyed by manifest key.
     *
     * @param entries key -> the provider class and digest that key's artifact must match. A key that
     *   is absent is UNTRUSTED, not unchecked.
     */
    internal fun install(entries: Map<String, ModuleTrust>) {
        installed = entries.toMap()
        ModuleArtifactLocator.forgetValidatedArtifacts()
    }

    /**
     * Trusts exactly the artifact at [artifact], by reading its bytes: the digest is computed here
     * rather than supplied, so a test cannot pass by asserting a digest it also invented.
     *
     * @param key manifest key, e.g. `bookmark`.
     * @param artifact the synthetic jar the test just wrote.
     * @param expectedProviders the provider classes the test's descriptor names, in order.
     */
    internal fun trust(key: String, artifact: Path, expectedProviders: List<String>) {
        install(
            mapOf(
                key to ModuleTrust(
                    key = key,
                    expectedProviders = expectedProviders,
                    expectedSha256 = ModuleArtifactLocator.sha256Hex(artifact),
                )
            )
        )
    }

    /**
     * Trusts a digest and provider list the test states outright -- the negative direction: a digest
     * that deliberately does not match the artifact on disk, or providers the artifact does not
     * declare.
     */
    internal fun trustLiterally(key: String, expectedSha256: String, expectedProviders: List<String>) {
        install(mapOf(key to ModuleTrust(key, expectedProviders, expectedSha256.lowercase())))
    }

    /** Restores the generated manifests as the trust source. Called from test teardown. */
    internal fun clear() {
        installed = null
        ModuleArtifactLocator.forgetValidatedArtifacts()
    }
}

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
 * What one sweep of abandoned private copies did (QA finding #3).
 *
 * It exists so the outcome is reported ONCE, as facts rather than as a running commentary, and so a
 * test asserts the outcome instead of parsing a log line: "reclaimed 78 MB" and "the sweep is broken"
 * are indistinguishable in a silent log, which is precisely the complaint the finding records.
 *
 * `internal` for the same reason [ModuleTrustAnchor] is: it is a contract between this file and
 * `:clojure-compat`'s own test source set, which the Kotlin plugin compiles as a friend of `main`.
 * It is NOT one of the eight SPI types a ported module may reference (AAP 0.2.4), and
 * `:module-verification` -- a separate Gradle project -- cannot see it either.
 *
 * @param directory the directory examined: the one `Files.createTempFile` writes private copies into.
 * @param examined prefixed directory entries considered, whatever the verdict. It can exceed the sum
 *   of the counts below by the number of entries that disappeared mid-walk -- their owner, or another
 *   sweep, got there first, which is neither this sweep's work nor a fault in it.
 * @param reclaimed entries unlinked.
 * @param bytesReclaimed what those entries occupied, read from their attributes before the unlink.
 * @param retainedInUse entries a live process still holds open, so old enough but demonstrably alive.
 * @param retainedRecent entries younger than the staleness cutoff, or created by this JVM.
 * @param retainedNotRegular entries that are not regular files -- a directory or a symbolic link is
 *   never followed and never removed.
 * @param failed entries whose inspection or unlink failed; each one is logged where it happened.
 * @param holderProbeAvailable whether the platform could answer "which live process holds this
 *   open". `false` means the age rule alone decided, which is a weaker statement and is reported as
 *   such rather than being read as "nobody holds it".
 */
internal class PrivateCopySweepReport(
    val directory: Path,
    val examined: Int,
    val reclaimed: Int,
    val bytesReclaimed: Long,
    val retainedInUse: Int,
    val retainedRecent: Int,
    val retainedNotRegular: Int,
    val failed: Int,
    val holderProbeAvailable: Boolean,
) {
    /** One line, ordered the way an operator asks the questions. */
    val summary: String
        get() = "reclaimed $reclaimed of $examined private module copy/copies ($bytesReclaimed byte(s)) " +
            "from $directory; retained $retainedInUse still held open, $retainedRecent too recent, " +
            "$retainedNotRegular not a regular file; $failed could not be processed; live-holder probe " +
            (if (holderProbeAvailable) "answered" else "unavailable, so age alone decided")
}

/**
 * Resolves a route prefix to the shaded jar that serves it, using the two mechanisms AAP 0.6.3
 * specifies and no others.
 *
 * Two mechanisms are rejected there for LOCATING THE MODULE ARTIFACT and neither is used for that
 * below: inspecting the protection domain of this class (it "would only ever identify the compat
 * jar") and parsing the JVM's class-path system property. The two location legs are separate
 * functions on purpose, so `ModulePackagingTest` can exercise each independently and neither is
 * discovered only in production.
 *
 * The protection domain IS read for a different question -- which artifact THIS CLASS came from, so
 * that the trust manifests are read from it rather than from whatever the classpath lists first
 * (`ownCodeSourceLocation`). That is the very fact the AAP's objection asserts it can establish, and
 * no code here derives a module path from it.
 */
private object ModuleArtifactLocator {

    /**
     * The module manifest, generated INTO the compat jar by `generateModulesProperties` in
     * `backend/clojure-compat/build.gradle.kts`. One
     * `<route-prefix-without-leading-slash>=<groupId>:<artifactId>:<version>` line per module; the
     * directory nesting is part of the contract.
     */
    const val MODULES_PROPERTIES_RESOURCE: String = "metabase/compat/modules.properties"

    /**
     * The digest half of the trust manifest, generated INTO the compat jar by `generateModuleDigests`
     * in `backend/clojure-compat/build.gradle.kts`. One `<key>.sha256=<lower-case hex>` line per
     * module, over the shaded artifact's bytes (QA finding S7-1).
     *
     * It is a SECOND resource rather than two more lines in the first for a build reason, recorded in
     * full in that script: its content depends on `:bookmarks:shadowJar`, and the coordinate manifest
     * is a main resource that `:bookmarks` compiles against, so combining them is a measured task
     * cycle. Nothing at run time depends on them being separate files.
     */
    const val MODULE_DIGESTS_RESOURCE: String = "metabase/compat/module-digests.properties"

    /** Attribute suffix carrying the one provider class an artifact may declare. */
    const val PROVIDER_ATTRIBUTE: String = "provider"

    /** Attribute suffix carrying the expected artifact digest. */
    const val DIGEST_ATTRIBUTE: String = "sha256"

    /**
     * Every attribute suffix this version understands.
     *
     * A manifest entry whose suffix is not here is REFUSED rather than ignored. That is deliberate
     * and it is a trust decision, not pedantry: the manifests are read out of this class's own jar,
     * so an unknown attribute cannot mean "written by a newer compat" -- it means the file is not the
     * file this code generated, and quietly ignoring a line in a trust manifest is how a trust
     * manifest gets bypassed.
     */
    private val KNOWN_ATTRIBUTES: Set<String> = setOf(PROVIDER_ATTRIBUTE, DIGEST_ATTRIBUTE)

    /** Hex length of a SHA-256, checked before a digest is compared so a truncated one is named. */
    private const val SHA256_HEX_LENGTH: Int = 64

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

    /**
     * The property `Files.createTempFile` resolves a temporary file against, and therefore the ONE
     * directory the stale-copy sweep looks in. Named here rather than at the two use sites so the
     * sweep and the copy can never drift apart onto two different directories.
     */
    private const val TEMPORARY_DIRECTORY_PROPERTY: String = "java.io.tmpdir"

    /**
     * How old a private copy must be before [sweepStalePrivateCopies] will treat it as abandoned.
     *
     * ### Why there is a threshold at all, and why it is the load-bearing rule
     *
     * A private copy is created by `Files.createTempFile` and then opened for writing WITHOUT
     * `CREATE` (see [createPrivateCopy]), so between those two calls a sibling JVM's copy exists as
     * an empty file that nothing holds and nothing has written. Unlinking a path in that window does
     * not inconvenience that JVM -- it fails its boot outright, with a
     * [ModuleArtifactNotFoundException] naming a path the operator will not be able to explain. The
     * threshold is what makes that window unreachable, and it is the only rule that holds on every
     * platform: the live-holder probe below answers on Linux and answers "cannot tell" elsewhere.
     *
     * ### Why one hour
     *
     * One hour is roughly 3 600 times the measured cost of the copy this protects (~0.8 s for the
     * 26 MB, 16 310-entry shaded bookmarks jar, the same figure [locate]'s documentation quotes), and
     * it is far longer than the create-to-open window of every leg: in production the copy is made
     * inside `resolveArtifactUrl` and the `URLClassLoader` opens it during `ServiceLoader` discovery
     * milliseconds later, so a copy that has been untouched for an hour and is held by nobody was
     * created by a JVM that is gone. The asymmetry decides the direction to round: a threshold that
     * is too long costs disk that the next start reclaims anyway, while one that is too short costs
     * a concurrent JVM its boot. So it errs long, and the holder probe -- not the clock -- is what
     * reclaims sooner where the platform can answer.
     *
     * QA's own inventory is the calibration: the orphans it found were 1.5 to 6 hours old, so an
     * hour reclaims every one of them on the next start, while the copy belonging to the JVM that
     * was still running (69 minutes old, and therefore already past this threshold) was retained
     * because a live process held it open.
     */
    private val STALE_PRIVATE_COPY_MINIMUM_AGE: Duration = Duration.ofHours(1)

    /**
     * Linux's process filesystem, consulted only to ask "does a live process hold this file open".
     * Absent on every other platform, which is a "cannot tell" and never a "nobody holds it".
     */
    private const val PROCESS_FILESYSTEM: String = "/proc"

    /** The per-process directory of open file descriptors, each entry a symbolic link to its target. */
    private const val PROCESS_DESCRIPTORS_DIRECTORY: String = "fd"

    /**
     * When this class was first touched, and therefore a sound lower bound on "created by this JVM":
     * nothing else in the JVM writes a [PRIVATE_COPY_PREFIX] file, and [createPrivateCopy] cannot run
     * before the object that declares it is initialised.
     *
     * It exists so a long-lived JVM cannot sweep its own copy: after an hour of uptime this JVM's own
     * private copy is older than [STALE_PRIVATE_COPY_MINIMUM_AGE], and while it is also in
     * [validatedArtifacts] and held open by its loader, a hygiene task should not depend on two other
     * facts being true to avoid deleting the artifact its own classes are loading from.
     */
    private val LOCATOR_INITIALISED_AT: Instant = Instant.now()

    /**
     * Flipped by the first sweep, so the second module in a multi-module JVM -- or a retry inside
     * [locate] -- walks the temporary directory zero further times. Atomic rather than a plain
     * `Boolean` because [sweepStalePrivateCopiesOnce] is reachable without [validationLock].
     */
    private val stalePrivateCopySweepPerformed = AtomicBoolean(false)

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
     * Reads the coordinate manifest from THIS class's own code source and returns every registered
     * key with its raw coordinate. Attribute lines (`<key>.provider=...`) are not coordinates and are
     * not returned; an attribute this version does not understand is refused (see [KNOWN_ATTRIBUTES]).
     *
     * Read on demand, never at class-initialisation time, which is what keeps this class loadable in
     * a JVM where no module artifact exists at all.
     */
    fun readCoordinates(): Map<String, String> = loadManifest(MODULES_PROPERTIES_RESOURCE).values

    /**
     * One trust manifest, parsed, with the copy it came from and every copy that was ignored.
     *
     * [values] holds the bare keys (`bookmark=metabase.backend:bookmarks:<version>`) and [attributes]
     * the qualified ones, key -> attribute -> value, so a reader asks for the fact it needs instead
     * of re-splitting property names at each call site.
     */
    private class ManifestEntries(
        val resourceName: String,
        val source: URL,
        val values: Map<String, String>,
        val attributes: Map<String, Map<String, String>>,
    ) {
        /** The value of [attribute] for [key], or `null` when the manifest does not record it. */
        fun attribute(key: String, attribute: String): String? = attributes[key]?.get(attribute)
    }

    /**
     * Reads one trust manifest from the copy that belongs to THIS class's own code source.
     *
     * ### The vector this closes (QA finding S7-1, "manifest coordinate redirect")
     *
     * The previous implementation called `getResource`, which answers with the FIRST copy on the
     * classpath. A `metabase/compat/modules.properties` planted in any earlier entry -- a directory,
     * a jar, anything the launch classpath happens to list first -- therefore decided which
     * coordinate was loaded, and QA used exactly that to redirect the module to an artifact of their
     * own. Reading the manifest is a trust decision, so it must not be answered by classpath order.
     *
     * ### How ownership is decided
     *
     * `ModuleClassLoader`'s protection domain names the code source this very class was loaded from.
     * When that is a jar -- which is EVERY production shape: the published compat jar resolved through
     * `deps.edn`, and the release uberjar its contents are merged into -- the manifest must come from
     * inside that same jar. Any other visible copy is ignored and named in a WARNING, so a planted
     * copy has no effect and is still reported. When our own jar carries no copy at all, the load
     * fails: a compat artifact without its own manifests is not one this build produced.
     *
     * When the code source is a DIRECTORY, this JVM is running from an exploded build tree -- a Gradle
     * test runtime, and only that -- and the class directory and the resource directory are separate
     * outputs, so "inside the same artifact" cannot be evaluated. There the rule is: among the visible
     * copies, prefer the single one that is NOT inside a jar, because a build-tree run's own resources
     * are never inside a jar and a jar-borne copy is by definition a different compat artifact. Two
     * exploded copies, or none with several jar-borne ones, is ambiguous and fails.
     *
     * ### Why this is not simply "more than one copy is an error"
     *
     * Measured on this checkout: `backend/build/clojure-classpath.txt` -- the retained-Clojure
     * classpath both Gradle test tasks append, produced by `clojure -A:dev:test:ee:ee-dev -Spath` --
     * contains `~/.m2/repository/metabase/backend/clojure-compat/<version>/clojure-compat-<version>.jar`,
     * because `deps.edn` lists that coordinate in its top-level `:deps` map (AAP 0.6.3). The version
     * `deps.edn` pins need not be the version Gradle has just built, so BOTH Gradle test JVMs
     * legitimately see two copies of this manifest, and a blanket rule would fail every test that
     * mounts a module while proving nothing: a second copy does not weaken anything as long as the
     * copy we READ is provably ours. Anchoring is the control; counting is not.
     *
     * @throws ModuleArtifactNotFoundException when no copy is visible at all -- that is an
     *   unpublished or hand-assembled classpath, not a tamper, and the message says how to fix it.
     * @throws ModuleArtifactUntrustedException when a copy is visible but cannot be attributed to
     *   this class's own code source, or when it carries an attribute this version does not know.
     */
    private fun loadManifest(resourceName: String): ManifestEntries {
        val visible: List<URL> = visibleCopiesOf(resourceName)
        if (visible.isEmpty()) {
            throw ModuleArtifactNotFoundException(
                "Classpath resource $resourceName is absent, so no module coordinate or trust " +
                    "record is known. Both trust manifests are generated into the clojure-compat jar " +
                    "by its `generateModulesProperties` and `generateModuleDigests` tasks -- publish " +
                    "the backend artifacts first with `bb backend-publish` " +
                    "(cd backend && ./gradlew publishToMavenLocal), which publishes the compat jar " +
                    "and the shaded module jar it pins together."
            )
        }
        val chosen: URL = selectOwnCopy(resourceName, visible)
        val properties = Properties()
        try {
            chosen.openStream().use { stream -> properties.load(stream) }
        } catch (failure: IOException) {
            throw ModuleArtifactNotFoundException(
                "Cannot read the module manifest $resourceName from $chosen.",
                failure
            )
        }
        val values = HashMap<String, String>()
        val attributes = HashMap<String, MutableMap<String, String>>()
        // Sorted so diagnostics list registered modules deterministically. Values are trimmed and
        // otherwise untouched: `Properties.load` ends the key at the first unescaped separator, so
        // the unescaped colons the generator writes arrive as literal characters, and an escaped
        // `\:` from any other writer arrives unescaped -- both parse identically below.
        properties.stringPropertyNames().sorted().forEach { name ->
            val value = properties.getProperty(name).trim()
            if (!name.contains('.')) {
                values[name] = value
                return@forEach
            }
            val attribute = name.substringAfterLast('.')
            if (attribute !in KNOWN_ATTRIBUTES) {
                throw ModuleArtifactUntrustedException(
                    "Trust manifest $chosen carries the entry \"$name\", whose attribute " +
                        "\"$attribute\" is not one this version of clojure-compat understands " +
                        "(${KNOWN_ATTRIBUTES.sorted().joinToString()}). These manifests are generated " +
                        "into this very jar, so an entry this code did not write means the file is " +
                        "not the file this build produced. Ignoring it is not an option: silently " +
                        "skipping a line in a trust manifest is how a trust manifest gets bypassed. " +
                        "Republish the backend artifacts with `bb backend-publish` " +
                        "(cd backend && ./gradlew publishToMavenLocal)."
                )
            }
            attributes.getOrPut(name.substringBeforeLast('.')) { HashMap() }[attribute] = value
        }
        return ManifestEntries(
            resourceName = resourceName,
            source = chosen,
            values = values.toSortedMap(),
            attributes = attributes.mapValues { (_, entries) -> entries.toMap() },
        )
    }

    /** Every distinct copy of [resourceName] the host classpath makes visible, in classpath order. */
    private fun visibleCopiesOf(resourceName: String): List<URL> {
        val found: List<URL> = try {
            ModuleClassLoader.hostClassLoader().getResources(resourceName).toList()
        } catch (failure: IOException) {
            throw ModuleArtifactNotFoundException(
                "Cannot enumerate copies of the module manifest $resourceName on the host classpath.",
                failure
            )
        }
        // One classpath entry listed twice yields the same URL twice; that is a launch-script
        // duplicate, not an ambiguity, so it is collapsed before anything is counted.
        return found.distinctBy(URL::toExternalForm)
    }

    /**
     * Picks the copy of [resourceName] that belongs to this class's own code source, per the rules
     * documented on [loadManifest], logging every copy it ignores.
     */
    private fun selectOwnCopy(resourceName: String, visible: List<URL>): URL {
        val ownCodeSource: Path? = ownCodeSourceLocation()
        val ownJar: Path? = ownCodeSource?.takeIf { path -> Files.isRegularFile(path) }
        if (ownJar != null) {
            val fromOwnJar = visible.filter { copy -> isInsideArchive(copy, ownJar) }
            if (fromOwnJar.size == 1) {
                reportIgnoredCopies(resourceName, fromOwnJar.single(), visible, "it is inside $ownJar")
                return fromOwnJar.single()
            }
            throw ModuleArtifactUntrustedException(
                "The trust manifest $resourceName cannot be attributed to this clojure-compat " +
                    "artifact. This class was loaded from $ownJar, ${fromOwnJar.size} of the " +
                    "${visible.size} visible copy/copies is/are inside it, and exactly one must be. " +
                    "Visible copies: ${visible.joinToString { copy -> copy.toExternalForm() }}. " +
                    "A copy that is not ours would decide which module artifact is loaded, which is " +
                    "the coordinate-redirect vector of QA finding S7-1, so this is refused rather " +
                    "than resolved by classpath order. If the compat jar genuinely lacks the " +
                    "manifest it is not an artifact this build produced: republish with " +
                    "`bb backend-publish` (cd backend && ./gradlew publishToMavenLocal)."
            )
        }
        // Exploded build tree (a Gradle test runtime). Our own resources are on the filesystem, never
        // inside a jar, so a jar-borne copy belongs to a different compat artifact -- typically the
        // older coordinate `deps.edn` pins, which the retained-Clojure classpath carries.
        val exploded = visible.filter { copy -> copy.protocol.equals("file", ignoreCase = true) }
        val chosen: URL = when {
            exploded.size == 1 -> exploded.single()
            exploded.isEmpty() && visible.size == 1 -> visible.single()
            else -> throw ModuleArtifactUntrustedException(
                "The trust manifest $resourceName is ambiguous: this class was loaded from " +
                    "${ownCodeSource ?: "a code source that cannot be determined"}, which is not an " +
                    "archive, so ownership is decided by \"exactly one copy outside a jar\" -- and " +
                    "${exploded.size} of the ${visible.size} visible copy/copies qualify. Visible " +
                    "copies: ${visible.joinToString { copy -> copy.toExternalForm() }}. Reading a " +
                    "trust manifest chosen by classpath order is the coordinate-redirect vector of " +
                    "QA finding S7-1, so this is refused."
            )
        }
        reportIgnoredCopies(
            resourceName,
            chosen,
            visible,
            "this class was loaded from an exploded build tree at " +
                "${ownCodeSource ?: "an undeterminable location"}, and it is the only copy outside " +
                "an archive",
        )
        return chosen
    }

    /** Names every copy that was NOT read, at WARNING: a planted manifest is inert, not invisible. */
    private fun reportIgnoredCopies(resourceName: String, chosen: URL, visible: List<URL>, why: String) {
        val ignored = visible.filterNot { copy -> copy.toExternalForm() == chosen.toExternalForm() }
        if (ignored.isEmpty()) {
            return
        }
        logger.log(
            System.Logger.Level.WARNING,
            "The host classpath carries ${visible.size} copies of the module trust manifest " +
                "$resourceName. Reading $chosen because $why; IGNORING " +
                "${ignored.joinToString { copy -> copy.toExternalForm() }}. An ignored copy cannot " +
                "redirect a module coordinate, but it is worth removing: on a Gradle test classpath " +
                "it is the clojure-compat coordinate deps.edn pins, and anywhere else it is " +
                "unexpected.",
        )
    }

    /**
     * The filesystem location this class was loaded from -- a jar in every production shape, a class
     * directory in a Gradle test runtime -- or `null` when the platform will not say.
     *
     * AAP 0.6.3 rejects inspecting the protection domain to LOCATE THE MODULE ARTIFACT, on the
     * grounds that it "would only ever identify the compat jar". That reasoning is exactly why it is
     * the right instrument HERE and there is no contradiction: this is not locating the module
     * artifact -- [candidateFor] still does that from the manifest and the local repository, and no
     * code below derives a module path from a code source. This asks the narrower question the AAP's
     * observation answers directly: which artifact is THIS CLASS's own, so that the manifest read is
     * anchored to it rather than to whatever the classpath lists first.
     */
    private fun ownCodeSourceLocation(): Path? {
        val location: URL? = try {
            ModuleClassLoader::class.java.protectionDomain?.codeSource?.location
        } catch (denied: SecurityException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Cannot read this class's own code source; the trust manifest will be anchored by " +
                    "the exploded-tree rule instead",
                denied,
            )
            null
        }
        if (location == null || !location.protocol.equals("file", ignoreCase = true)) {
            return null
        }
        return pathOf(location)
    }

    /** Whether [resource] is an entry of the archive at [archive] -- the `jar:file:...!/entry` form. */
    private fun isInsideArchive(resource: URL, archive: Path): Boolean {
        if (!resource.protocol.equals("jar", ignoreCase = true)) {
            return false
        }
        val outer = resource.toExternalForm().removePrefix("jar:").substringBefore("!/")
        if (!outer.startsWith("file:")) {
            return false
        }
        val outerPath: Path = try {
            Paths.get(URI(outer))
        } catch (malformed: URISyntaxException) {
            return notTheSameArchive(resource, malformed)
        } catch (invalid: InvalidPathException) {
            return notTheSameArchive(resource, invalid)
        } catch (foreign: IllegalArgumentException) {
            return notTheSameArchive(resource, foreign)
        }
        return try {
            Files.isSameFile(outerPath, archive)
        } catch (unreadable: IOException) {
            // One of the two paths cannot be stat'ed; fall back to a normalised textual comparison
            // rather than claiming -- or denying -- ownership on the strength of a failed stat.
            logger.log(
                System.Logger.Level.DEBUG,
                "Cannot compare $outerPath with $archive on the filesystem; falling back to a " +
                    "normalised path comparison",
                unreadable,
            )
            outerPath.toAbsolutePath().normalize() == archive.toAbsolutePath().normalize()
        }
    }

    /** An archive URL that cannot be turned into a path is not ours, and the reason is recorded. */
    private fun notTheSameArchive(resource: URL, failure: Exception): Boolean {
        logger.log(
            System.Logger.Level.DEBUG,
            "Cannot resolve the archive carrying $resource to a filesystem path; it is treated as " +
                "not belonging to this class's own code source",
            failure,
        )
        return false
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
        // Resolved BEFORE anything is copied or opened: an unpinned module must fail without this
        // JVM first spending a 26 MB copy and a full read on bytes it was never going to accept.
        val trust = trustFor(key, routePrefix)
        synchronized(validationLock) {
            // Before the first private copy of this JVM's life, and at most once however many
            // modules or retries follow: reclaim the copies abandoned by JVMs that were killed
            // rather than shut down (QA finding #3). It runs first so a temporary directory filled
            // by previous boots is relieved BEFORE 26 MB more is written into it, and it is a
            // precondition for nothing -- every failure inside it is logged and dropped.
            reclaimStalePrivateCopies()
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
                    validateArtifact(usable, coordinate, key, candidate.location, trust)
                } catch (untrusted: ModuleArtifactUntrustedException) {
                    // NOT retried, and the distinction matters: a digest or provider mismatch reads
                    // identically on every attempt, so a retry would delay the report by seconds and
                    // log a tamper as "a publication may be writing it right now". The private copy
                    // goes, for the same reason a corrupt one does -- and because leaving a rejected
                    // artifact on disk under a predictable-looking name is not a favour to anybody.
                    if (isPrivateCopy) {
                        deleteQuietly(usable)
                    }
                    throw untrusted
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
     * The provider class and digest this build recorded for [key], or a refusal.
     *
     * ### Fail closed, deliberately
     *
     * A key with no recorded digest, or no recorded provider, is the exact state QA exploited: an
     * artifact accepted on the strength of being readable. So it is refused, and the message
     * distinguishes the two reasons an operator can actually be in -- a compat jar built before this
     * control existed, or a manifest whose key set has drifted from the coordinate manifest's.
     * "Warn and continue" was considered and rejected: a trust control that can be turned off by
     * deleting a line is not a trust control, and the failure it prevents is arbitrary code execution.
     *
     * ### The test-substitution branch
     *
     * When `clojure-compat`'s own suites have installed a [ModuleTrustAnchor] override it is the sole
     * source, including for keys it does not carry (those are refused, not waved through). See that
     * object for why the seam exists and why it is invisible to `:bookmarks` and to
     * `:module-verification`.
     */
    fun trustFor(key: String, routePrefix: String): ModuleTrust {
        ModuleTrustAnchor.installedTrust()?.let { installed ->
            return installed[key]
                ?: throw ModuleArtifactUntrustedException(
                    "No trust record is installed for module \"$key\" (route prefix \"$routePrefix\"). " +
                        "A test has installed a ModuleTrustAnchor override, which is authoritative: " +
                        "keys it does not carry are refused exactly as an unrecorded key is refused " +
                        "in production. Installed keys: " +
                        "${installed.keys.sorted().joinToString().ifEmpty { "(none)" }}."
                )
        }
        val modules = loadManifest(MODULES_PROPERTIES_RESOURCE)
        val expectedProvider = modules.attribute(key, PROVIDER_ATTRIBUTE)
            ?: throw unpinnedModule(
                key = key,
                routePrefix = routePrefix,
                resourceName = MODULES_PROPERTIES_RESOURCE,
                source = modules.source,
                missing = "expected provider class (`$key.$PROVIDER_ATTRIBUTE`)",
                generator = "generateModulesProperties",
            )
        val digests = loadManifest(MODULE_DIGESTS_RESOURCE)
        val expectedDigest = digests.attribute(key, DIGEST_ATTRIBUTE)
            ?: throw unpinnedModule(
                key = key,
                routePrefix = routePrefix,
                resourceName = MODULE_DIGESTS_RESOURCE,
                source = digests.source,
                missing = "expected artifact digest (`$key.$DIGEST_ATTRIBUTE`)",
                generator = "generateModuleDigests",
            )
        val normalisedDigest = expectedDigest.lowercase()
        if (!isSha256Hex(normalisedDigest)) {
            throw ModuleArtifactUntrustedException(
                "The digest recorded for module \"$key\" in ${digests.source} is \"$expectedDigest\", " +
                    "which is not a $SHA256_HEX_LENGTH-character hex SHA-256. A malformed expectation " +
                    "cannot be compared against anything, and treating it as \"no expectation\" would " +
                    "turn a corrupt trust manifest into an unpinned module. Republish the backend " +
                    "artifacts with `bb backend-publish` (cd backend && ./gradlew publishToMavenLocal)."
            )
        }
        return ModuleTrust(
            key = key,
            expectedProviders = listOf(expectedProvider),
            expectedSha256 = normalisedDigest,
        )
    }

    /** The one "this module is not pinned" message, so both halves of the manifest report alike. */
    private fun unpinnedModule(
        key: String,
        routePrefix: String,
        resourceName: String,
        source: URL,
        missing: String,
        generator: String,
    ): ModuleArtifactUntrustedException =
        ModuleArtifactUntrustedException(
            "Module \"$key\" (route prefix \"$routePrefix\") has no $missing in $resourceName, read " +
                "from $source. THE MODULE IS THEREFORE NOT LOADED: an artifact that nothing pins is " +
                "accepted on the strength of being readable, which is the arbitrary-code-execution " +
                "vector of QA finding S7-1, so this fails closed rather than trusting whatever is on " +
                "disk. Two things produce this state: a clojure-compat jar built before this control " +
                "existed, or a manifest whose keys have drifted. Both are fixed the same way -- " +
                "republish the backend artifacts so the compat jar and the shaded module jar it pins " +
                "come from one build: `bb backend-publish` " +
                "(cd backend && ./gradlew publishToMavenLocal). The record is written by the " +
                "`$generator` task in backend/clojure-compat/build.gradle.kts."
        )

    /** Lower-case hex, exactly [SHA256_HEX_LENGTH] characters. */
    private fun isSha256Hex(candidate: String): Boolean =
        candidate.length == SHA256_HEX_LENGTH && candidate.all { character ->
            character in '0'..'9' || character in 'a'..'f'
        }

    /**
     * Lower-case hex SHA-256 of [artifact], streamed.
     *
     * Streamed rather than read whole because the shaded bookmarks jar is ~26 MB, and this runs on
     * the request that first mounts the module. The cost is one additional pass over the artifact, on
     * top of the CRC drain that already reads it end to end -- measured together at well under two
     * seconds for that jar, once per JVM.
     *
     * `internal` rather than private so [ModuleTrustAnchor] can compute the digest of a synthetic
     * artifact with the same code the check uses; a test that computed it differently would be
     * testing its own arithmetic.
     */
    fun sha256Hex(artifact: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(Files.newInputStream(artifact)).use { stream ->
            val buffer = ByteArray(DRAIN_BUFFER_BYTES)
            var read = stream.read(buffer)
            while (read >= 0) {
                digest.update(buffer, 0, read)
                read = stream.read(buffer)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    /** Drops every remembered verdict, so a change of trust cannot be answered from a stale one. */
    fun forgetValidatedArtifacts() {
        synchronized(validationLock) { validatedArtifacts.clear() }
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
     * **`deleteOnExit` is kept, and it is not the whole answer.** It reclaims the copy on an ORDERLY
     * exit, which QA confirmed directly (SIGTERM to a running instance took the temporary directory
     * from five copies to four), it costs one entry on a JVM-wide list, and it is the only mechanism
     * that reclaims within the lifetime of the JVM that made the copy. What it cannot do is survive
     * `kill -9` or a cgroup OOM kill, because the hook never runs -- and that left 26 MB per killed
     * JVM on disk forever, three orphans and ~78 MB in QA's own inventory (finding #3). The two
     * mechanisms are therefore complementary rather than alternatives:
     * [sweepStalePrivateCopies] reclaims on the NEXT start what an abnormal termination stranded, and
     * this hook keeps reclaiming immediately in the ordinary case rather than leaving every copy to
     * wait an hour for a successor process that may never start.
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

    // =============================================================================================
    // Reclaiming the copies an abnormal termination stranded (QA finding #3)
    // =============================================================================================

    /**
     * The production entry to the sweep: once per JVM, before the first private copy, never fatal.
     *
     * Called from [locate] while [validationLock] is held, so the sweep and the copy that follows it
     * cannot interleave with a second thread doing the same thing. Two conditions gate it, and both
     * are stated as facts about this JVM rather than as configuration -- there is no property, no
     * setting and no public entry point that turns the sweep on or off:
     *
     *  * **A test trust override means this is not a host to sweep.** [ModuleTrustAnchor] documents
     *    that an override can only be installed from `:clojure-compat`'s own test source set. In that
     *    JVM the temporary directory belongs to a developer's machine or a CI agent, shared with
     *    processes this suite knows nothing about, and the copies it makes are synthetic artifacts
     *    measured in kilobytes rather than the 26 MB this sweep exists to reclaim. Acting on files it
     *    cannot attribute is the one thing a hygiene task must not do, so it declines -- and the
     *    behaviour itself is still covered, because the tests drive [sweepStalePrivateCopies]
     *    directly against directories they create.
     *  * **Nothing it can raise may reach the caller.** The sweep is housekeeping on the path that
     *    mounts a module; a boot that fails because a temporary directory could not be listed would
     *    be a far worse defect than the 26 MB it was trying to reclaim. `IOException` is caught
     *    inside the walk, and this net additionally catches the runtime failures a filesystem can
     *    still produce at the edges -- `DirectoryIteratorException`, `InvalidPathException`,
     *    `SecurityException` -- so the outcome of a broken sweep is one DEBUG line.
     */
    private fun reclaimStalePrivateCopies() {
        if (ModuleTrustAnchor.installedTrust() != null) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Stale private-copy sweep declined: a test trust override is installed, so this JVM is " +
                    "clojure-compat's own suite and the temporary directory is not one it may act on.",
            )
            return
        }
        try {
            val directory = temporaryFileDirectory() ?: return
            val report = sweepStalePrivateCopiesOnce(directory) ?: return
            // Reported once, with the two numbers the finding asks for -- how many and how much --
            // because a silent reclamation of 78 MB reads exactly like a sweep that never ran.
            logger.log(
                if (report.reclaimed > 0) System.Logger.Level.INFO else System.Logger.Level.DEBUG,
                "Stale module private copies: ${report.summary}",
            )
        } catch (failure: IOException) {
            logger.log(System.Logger.Level.DEBUG, "The stale private-copy sweep could not run", failure)
        } catch (failure: RuntimeException) {
            logger.log(System.Logger.Level.DEBUG, "The stale private-copy sweep could not run", failure)
        }
    }

    /**
     * The directory `Files.createTempFile` writes into, or `null` when the platform will not say.
     *
     * Read from the same property the JDK reads rather than remembered from a previous copy, so the
     * sweep looks where the next copy will actually be written.
     */
    private fun temporaryFileDirectory(): Path? {
        val configured = System.getProperty(TEMPORARY_DIRECTORY_PROPERTY)
        if (configured.isNullOrBlank()) {
            logger.log(
                System.Logger.Level.DEBUG,
                "No $TEMPORARY_DIRECTORY_PROPERTY is set, so there is no directory to sweep for stale " +
                    "module private copies.",
            )
            return null
        }
        return try {
            Paths.get(configured)
        } catch (invalid: InvalidPathException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "$TEMPORARY_DIRECTORY_PROPERTY=$configured does not name a directory on this platform",
                invalid,
            )
            null
        }
    }

    /**
     * Runs the sweep at most once per JVM, over [directory], and reports what it did.
     *
     * @return the outcome, or `null` when this JVM has already swept -- a second module mounting, or
     *   [locate] retrying a publication in flight, must not walk the temporary directory again.
     */
    internal fun sweepStalePrivateCopiesOnce(directory: Path): PrivateCopySweepReport? {
        if (!stalePrivateCopySweepPerformed.compareAndSet(false, true)) {
            return null
        }
        // Reentrant: `locate` already holds this monitor when it calls in, and the internal test
        // entry does not, so the lock is taken here rather than assumed.
        val ownCopies: Set<Path> = synchronized(validationLock) {
            validatedArtifacts.values.mapNotNull { validated -> absolutePathOrNull(validated.path) }.toSet()
        }
        return sweepStalePrivateCopies(
            directory = directory,
            staleBefore = Instant.now().minus(STALE_PRIVATE_COPY_MINIMUM_AGE),
            ownedSince = LOCATOR_INITIALISED_AT,
            retain = ownCopies,
            holders = ::pathsHeldByLiveProcesses,
        )
    }

    /** The staleness threshold, for a caller -- a test -- that must not restate the policy. */
    internal fun stalePrivateCopyMinimumAge(): Duration = STALE_PRIVATE_COPY_MINIMUM_AGE

    /** The one prefix every private copy carries, for a caller that must plant a realistic file. */
    internal fun privateCopyPrefix(): String = PRIVATE_COPY_PREFIX

    /** How one prefixed entry was disposed of, so the walk reads as a tally rather than as branches. */
    private enum class PrivateCopyVerdict {
        /** Unlinked, and its bytes counted. */
        RECLAIMED,

        /** Old enough, but a live process demonstrably holds it open. */
        IN_USE,

        /** Younger than the staleness cutoff, or created during this JVM's own lifetime. */
        RECENT,

        /** Not a regular file: a directory or a symbolic link, neither followed nor removed. */
        NOT_REGULAR,

        /** Gone before this sweep could act -- its owner, or another sweep, got there first. */
        VANISHED,

        /** Could not be inspected or unlinked; the reason is logged where it was seen. */
        FAILED,
    }

    /** One entry's verdict and, when it was reclaimed, what it occupied. */
    private class PrivateCopyOutcome(val verdict: PrivateCopyVerdict, val bytes: Long = 0L)

    /**
     * Reclaims the private copies that abnormal JVM terminations left behind in [directory]
     * (QA finding #3), and reports what it did.
     *
     * ### The problem, exactly as QA framed it
     *
     * [createPrivateCopy] registers `deleteOnExit`, which reclaims on an orderly exit and cannot
     * reclaim on `kill -9` or a cgroup OOM kill, because the hook never runs. Each killed JVM
     * therefore stranded a 26 MB copy that nothing would ever remove: QA measured three orphans
     * (~78 MB) and 130 MB across five copies. Nothing here changes the copy itself -- it is the
     * documented fix for the time-of-check/time-of-use gap of finding #9, which the QA run hit 20
     * times in 3 129 reads while two publishers raced. This adds the reclamation the copy always
     * needed.
     *
     * ### The five rules, each of which is load-bearing
     *
     *  1. **Scope.** Only regular files DIRECTLY in [directory] whose name starts with
     *     [PRIVATE_COPY_PREFIX] -- the same constant [createPrivateCopy] builds the name from, read
     *     rather than restated, so a rename cannot leave the sweep hunting for a name nothing writes.
     *     There is no recursion, no glob, and no directory is ever removed. Attributes are read with
     *     [LinkOption.NOFOLLOW_LINKS], so a symbolic link planted under a matching name is reported
     *     as "not a regular file" instead of being followed to whatever it now points at.
     *  2. **Nothing this JVM owns.** [retain] carries the copies this JVM has already validated, and
     *     [ownedSince] its own start, so neither the artifact its classes are loading from nor a copy
     *     it is in the middle of making can be a candidate -- independently of the two other facts
     *     (in the cache, and held open) that would also protect it.
     *  3. **Age, which is the safety rule and not a nicety.** A sibling JVM sits in a window between
     *     `Files.createTempFile` and the `WRITE`-without-`CREATE` open, and unlinking its path there
     *     turns its boot into a [ModuleArtifactNotFoundException]. Only files last modified strictly
     *     before [staleBefore] are candidates; [STALE_PRIVATE_COPY_MINIMUM_AGE] explains the value.
     *  4. **Ask the platform where it can answer.** [holders] returns the paths live processes hold
     *     open -- on Linux, from `/proc/<pid>/fd`. A file in that set is retained however old it is:
     *     QA's own inventory contained a copy 69 minutes old, past the threshold, belonging to a
     *     running instance. A `null` return means "cannot tell" (no `/proc`, or a non-root user that
     *     sees only its own processes) and falls back to rule 3 alone. It never means "nobody holds
     *     it", which is the reading that would turn a diagnostic into a defect.
     *  5. **It cannot fail a boot.** Every failure is counted and logged at DEBUG: an unlistable
     *     directory ends the sweep, an unreadable or unremovable entry ends only itself. No exception
     *     leaves this function.
     *
     * ### What it deliberately does not attempt
     *
     * It does not sweep any directory other than the one the next copy will be written into; it does
     * not try to identify or signal the process that stranded a copy; it does not remove a file whose
     * name it does not recognise, however plausibly it sits in a temporary directory; it does not
     * verify that a candidate is a jar, because a truncated or empty copy is exactly what an abnormal
     * termination leaves and refusing to reclaim it would defeat the purpose; and it takes no lock
     * over the directory, because there is no lock a killed JVM could have released.
     *
     * `internal` rather than private so `ModuleClassLoaderTest` can drive it against directories it
     * creates itself -- the host temporary directory is shared, and a test must act only on files it
     * planted, which is also why [reclaimStalePrivateCopies] declines to sweep at all in that JVM.
     *
     * @param directory the directory to examine; nothing outside it is read or written.
     * @param staleBefore a candidate must have been last modified strictly before this instant.
     * @param ownedSince this JVM's lower bound: an entry modified at or after it is left alone.
     * @param retain absolute paths that must survive whatever their age -- this JVM's own copies.
     * @param holders the live-holder probe, or a function returning `null` where none is available.
     */
    internal fun sweepStalePrivateCopies(
        directory: Path,
        staleBefore: Instant,
        ownedSince: Instant,
        retain: Set<Path>,
        holders: () -> Set<Path>?,
    ): PrivateCopySweepReport {
        val held: Set<Path>? = liveHolders(holders)
        val protectedPaths: Set<Path> = retain.mapNotNull(::absolutePathOrNull).toSet()
        var examined = 0
        var reclaimed = 0
        var bytesReclaimed = 0L
        var inUse = 0
        var recent = 0
        var notRegular = 0
        var failed = 0
        try {
            Files.newDirectoryStream(directory) { entry -> isPrivateCopyName(entry) }.use { entries ->
                for (entry in entries) {
                    examined += 1
                    val outcome = disposeOfPrivateCopy(entry, staleBefore, ownedSince, protectedPaths, held)
                    when (outcome.verdict) {
                        PrivateCopyVerdict.RECLAIMED -> {
                            reclaimed += 1
                            bytesReclaimed += outcome.bytes
                        }
                        PrivateCopyVerdict.IN_USE -> inUse += 1
                        PrivateCopyVerdict.RECENT -> recent += 1
                        PrivateCopyVerdict.NOT_REGULAR -> notRegular += 1
                        PrivateCopyVerdict.FAILED -> failed += 1
                        // Counted in `examined` and nowhere else: an entry that disappeared while the
                        // walk was in progress is neither this sweep's work nor a problem with it.
                        PrivateCopyVerdict.VANISHED -> Unit
                    }
                }
            }
        } catch (unlistable: IOException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Cannot list $directory for stale module private copies; the sweep stops here having " +
                    "reclaimed $reclaimed of $examined",
                unlistable,
            )
        } catch (interrupted: DirectoryIteratorException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Listing $directory for stale module private copies failed part way through, having " +
                    "reclaimed $reclaimed of $examined",
                interrupted,
            )
        } catch (denied: SecurityException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Not permitted to list $directory for stale module private copies",
                denied,
            )
        }
        return PrivateCopySweepReport(
            directory = directory,
            examined = examined,
            reclaimed = reclaimed,
            bytesReclaimed = bytesReclaimed,
            retainedInUse = inUse,
            retainedRecent = recent,
            retainedNotRegular = notRegular,
            failed = failed,
            holderProbeAvailable = held != null,
        )
    }

    /** Whether a directory entry carries the one name [createPrivateCopy] gives a private copy. */
    private fun isPrivateCopyName(entry: Path): Boolean =
        entry.fileName?.toString()?.startsWith(PRIVATE_COPY_PREFIX) == true

    /**
     * Applies rules 1 to 4 to one entry and, when all four allow it, unlinks it.
     *
     * The unlink is `deleteIfExists`, which removes the NAME and never follows it, so a path swapped
     * for a symbolic link between the attribute read and the unlink costs the link rather than
     * whatever it points at -- the same reasoning that makes [createPrivateCopy]'s open strict.
     */
    private fun disposeOfPrivateCopy(
        candidate: Path,
        staleBefore: Instant,
        ownedSince: Instant,
        retain: Set<Path>,
        held: Set<Path>?,
    ): PrivateCopyOutcome {
        val attributes: BasicFileAttributes = try {
            Files.readAttributes(candidate, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (vanished: NoSuchFileException) {
            logger.log(System.Logger.Level.DEBUG, "$candidate vanished before it could be examined", vanished)
            return PrivateCopyOutcome(PrivateCopyVerdict.VANISHED)
        } catch (unreadable: IOException) {
            logger.log(System.Logger.Level.DEBUG, "Cannot read the attributes of $candidate", unreadable)
            return PrivateCopyOutcome(PrivateCopyVerdict.FAILED)
        } catch (denied: SecurityException) {
            logger.log(System.Logger.Level.DEBUG, "Not permitted to read the attributes of $candidate", denied)
            return PrivateCopyOutcome(PrivateCopyVerdict.FAILED)
        }
        if (!attributes.isRegularFile) {
            return PrivateCopyOutcome(PrivateCopyVerdict.NOT_REGULAR)
        }
        val absolute = absolutePathOrNull(candidate)
            ?: return PrivateCopyOutcome(PrivateCopyVerdict.FAILED)
        if (absolute in retain) {
            return PrivateCopyOutcome(PrivateCopyVerdict.RECENT)
        }
        val modified: Instant = attributes.lastModifiedTime().toInstant()
        if (!modified.isBefore(ownedSince) || !modified.isBefore(staleBefore)) {
            return PrivateCopyOutcome(PrivateCopyVerdict.RECENT)
        }
        if (held != null && isHeldOpen(absolute, candidate, held)) {
            logger.log(
                System.Logger.Level.DEBUG,
                "Retaining $candidate: it is older than the staleness threshold but a live process " +
                    "holds it open, so the JVM that made it is still running.",
            )
            return PrivateCopyOutcome(PrivateCopyVerdict.IN_USE)
        }
        val size = attributes.size()
        return try {
            if (Files.deleteIfExists(candidate)) {
                logger.log(
                    System.Logger.Level.DEBUG,
                    "Reclaimed the abandoned module private copy $candidate ($size byte(s), last " +
                        "modified $modified)",
                )
                PrivateCopyOutcome(PrivateCopyVerdict.RECLAIMED, size)
            } else {
                PrivateCopyOutcome(PrivateCopyVerdict.VANISHED)
            }
        } catch (failure: IOException) {
            logger.log(System.Logger.Level.DEBUG, "Cannot remove the abandoned copy $candidate", failure)
            PrivateCopyOutcome(PrivateCopyVerdict.FAILED)
        } catch (denied: SecurityException) {
            logger.log(System.Logger.Level.DEBUG, "Not permitted to remove $candidate", denied)
            PrivateCopyOutcome(PrivateCopyVerdict.FAILED)
        }
    }

    /** [path] as an absolute, normalised path, or `null` when the platform will not say. */
    private fun absolutePathOrNull(path: Path): Path? =
        try {
            path.toAbsolutePath().normalize()
        } catch (denied: SecurityException) {
            logger.log(System.Logger.Level.DEBUG, "Not permitted to resolve $path against the working directory", denied)
            null
        }

    /**
     * Whether [held] names this candidate, comparing both the normalised path and the real one.
     *
     * Both, because the two sides can spell the same file differently: `/proc` reports the path with
     * every directory link already resolved, while [TEMPORARY_DIRECTORY_PROPERTY] may name a
     * directory reached through one (`/tmp` on macOS being the standard example). A mismatch would
     * silently downgrade rule 4 to rule 3, which is safe but weaker, so it is spelled out here
     * instead of being left to chance.
     */
    private fun isHeldOpen(absolute: Path, candidate: Path, held: Set<Path>): Boolean {
        if (absolute in held) {
            return true
        }
        return try {
            candidate.toRealPath() in held
        } catch (unreadable: IOException) {
            false
        } catch (denied: SecurityException) {
            false
        }
    }

    /** Runs the live-holder probe, treating any failure of the probe itself as "cannot tell". */
    private fun liveHolders(holders: () -> Set<Path>?): Set<Path>? =
        try {
            holders()
        } catch (failure: IOException) {
            logger.log(System.Logger.Level.DEBUG, "The live-holder probe failed; age alone will decide", failure)
            null
        } catch (failure: RuntimeException) {
            logger.log(System.Logger.Level.DEBUG, "The live-holder probe failed; age alone will decide", failure)
            null
        }

    /**
     * The private-copy paths that live processes currently hold open, or `null` when this platform
     * cannot be asked.
     *
     * Reads `/proc/<pid>/fd`, whose entries are symbolic links to the files each process has open, and
     * keeps only targets carrying [PRIVATE_COPY_PREFIX] -- so the returned set is bounded by the
     * number of module copies on the host rather than by the number of open files on it.
     *
     * Three "cannot tell" outcomes, all reported as `null` rather than as an empty set, because an
     * empty set asserts that nobody holds anything:
     *
     *  * there is no `/proc` -- every platform other than Linux;
     *  * `/proc` cannot be listed at all;
     *  * no process's descriptor directory could be read, which is what a hardened kernel
     *    (`hidepid`) produces.
     *
     * A partially readable `/proc` -- the ordinary case for a non-root user, which sees only its own
     * processes -- returns what it could see. Rule 3 is what covers the rest, which is why the age
     * threshold and not this probe is the load-bearing safety rule.
     */
    private fun pathsHeldByLiveProcesses(): Set<Path>? {
        val processFilesystem: Path = try {
            Paths.get(PROCESS_FILESYSTEM)
        } catch (invalid: InvalidPathException) {
            return null
        }
        if (!Files.isDirectory(processFilesystem)) {
            logger.log(
                System.Logger.Level.DEBUG,
                "$PROCESS_FILESYSTEM is not available, so which processes hold a module copy open " +
                    "cannot be established on this platform; the staleness threshold alone decides.",
            )
            return null
        }
        val held = HashSet<Path>()
        var processesRead = 0
        var processesUnreadable = 0
        try {
            Files.newDirectoryStream(processFilesystem) { entry -> isProcessDirectory(entry) }.use { processes ->
                for (process in processes) {
                    when (collectHolders(process.resolve(PROCESS_DESCRIPTORS_DIRECTORY), held)) {
                        true -> processesRead += 1
                        false -> processesUnreadable += 1
                    }
                }
            }
        } catch (unlistable: IOException) {
            logger.log(System.Logger.Level.DEBUG, "Cannot list $PROCESS_FILESYSTEM", unlistable)
            return null
        } catch (interrupted: DirectoryIteratorException) {
            logger.log(System.Logger.Level.DEBUG, "Listing $PROCESS_FILESYSTEM was interrupted", interrupted)
            return null
        } catch (denied: SecurityException) {
            logger.log(System.Logger.Level.DEBUG, "Not permitted to list $PROCESS_FILESYSTEM", denied)
            return null
        }
        logger.log(
            System.Logger.Level.DEBUG,
            "Live-holder probe: read the open files of $processesRead process(es), could not read " +
                "$processesUnreadable, and found ${held.size} module private copy/copies held open.",
        )
        return if (processesRead > 0) held else null
    }

    /** Whether a `/proc` entry is a process directory, which is to say a numeric one. */
    private fun isProcessDirectory(entry: Path): Boolean {
        val name = entry.fileName?.toString() ?: return false
        return name.isNotEmpty() && name.all { character -> character in '0'..'9' }
    }

    /**
     * Adds every private copy [descriptors] shows open into [into].
     *
     * @return `true` when the directory was read, `false` when it could not be -- another user's
     *   process, or one that exited between the listing and this call, both of which are ordinary and
     *   neither of which is an error.
     */
    private fun collectHolders(descriptors: Path, into: MutableSet<Path>): Boolean {
        try {
            Files.newDirectoryStream(descriptors).use { entries ->
                for (entry in entries) {
                    addHolderTarget(entry, into)
                }
            }
        } catch (unreadable: IOException) {
            return false
        } catch (interrupted: DirectoryIteratorException) {
            return false
        } catch (denied: SecurityException) {
            return false
        }
        return true
    }

    /** Resolves one descriptor link and records its target when that target is a private copy. */
    private fun addHolderTarget(descriptor: Path, into: MutableSet<Path>) {
        val target: Path = try {
            Files.readSymbolicLink(descriptor)
        } catch (notAvailable: IOException) {
            // The descriptor was closed, or the process exited, between the listing and this read;
            // and a socket or a pipe is not a link to a path at all. Neither names a holder.
            return
        } catch (unsupported: UnsupportedOperationException) {
            return
        }
        if (!isPrivateCopyName(target)) {
            return
        }
        absolutePathOrNull(target)?.let(into::add)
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
     * ### Passes 3 and 4: identity, not integrity (QA finding S7-1)
     *
     * Everything above establishes that a write completed. None of it says WHOSE bytes arrived, and
     * the CRCs a zip carries are the writer's own -- a repack recomputes them, which is exactly what
     * QA did. So after the artifact is known to be readable it is checked against what this build
     * recorded about it, in this order:
     *
     *  3. **SHA-256 over the bytes about to be loaded.** Computed over [jar], which for the
     *     repository and nested-embedded legs is the PRIVATE COPY -- so the bytes checked are
     *     provably the bytes a `URLClassLoader` will read, not a source another process may replace
     *     between the check and the use.
     *  4. **The provider class the artifact's own descriptor names**, compared against
     *     [ModuleTrust.expectedProvider]. Read as TEXT out of the zip entry, deliberately: at this
     *     point the rogue class is inert data in an archive, and refusing here means it is never
     *     passed to a classloader, never instantiated by `ServiceLoader`, and its static initialiser
     *     never runs. QA's marker recorded that initialiser, the constructor, `routePrefix`,
     *     `operations`, `init` and `handle` all executing; every one of those is downstream of this
     *     check.
     *
     * Pass 4 is strictly redundant against a byte-level tamper -- a changed descriptor changes the
     * digest -- and it is kept anyway, because the two answer different questions and cost nothing
     * next to each other: pass 3 asks "are these the recorded bytes", pass 4 asks "does this artifact
     * claim the class we expect", and a build that mismatched its own manifests would fail 4 with a
     * message naming both classes rather than 3 with a message naming two hex strings.
     *
     * A failure of either is a [ModuleArtifactUntrustedException], never retried. See that class.
     *
     * @throws ModuleArtifactCorruptException naming the coordinate, the location searched, the copy
     *   read, the failing entry where one is known, and the republish command.
     * @throws ModuleArtifactUntrustedException if the artifact's digest is not the recorded one, or
     *   its descriptor names a provider other than the recorded one.
     */
    private fun validateArtifact(
        jar: Path,
        coordinate: Coordinate,
        key: String,
        location: String,
        trust: ModuleTrust,
    ) {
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

        // ---- Pass 3: the artifact's identity ----------------------------------------------------
        val actualDigest: String = try {
            sha256Hex(jar)
        } catch (unreadable: IOException) {
            throw corruptArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "its bytes cannot be re-read to compute a SHA-256 " +
                    "(${unreadable.javaClass.name}: ${unreadable.message}), although its " +
                    "$centralDirectoryEntries entries read cleanly a moment ago",
                cause = unreadable,
                // The file was readable seconds ago and is not now: a concurrent publish is the only
                // ordinary explanation, so the repository leg is allowed its retries.
                mayBeAPublishInFlight = true,
            )
        }
        if (actualDigest != trust.expectedSha256) {
            throw untrustedArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "its SHA-256 is $actualDigest, and the digest this clojure-compat artifact " +
                    "records for module \"$key\" is ${trust.expectedSha256}. The file is a readable, " +
                    "CRC-clean jar of $centralDirectoryEntries entries -- so this is NOT corruption: " +
                    "these are intact bytes that this build did not produce. A zip's CRCs are written " +
                    "by whoever wrote the zip, which is why they cannot answer this question and this " +
                    "digest can",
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

        // ---- Pass 4: the provider the artifact claims, while it is still inert text --------------
        val declaredProviders: List<String> = readDeclaredProviders(jar, coordinate, key, location)
        if (declaredProviders != trust.expectedProviders) {
            throw untrustedArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "its $PROVIDER_DESCRIPTOR_RESOURCE declares " +
                    "${declaredProviders.joinToString().ifEmpty { "no class at all" }}, and the only " +
                    "provider(s) this clojure-compat artifact records for module \"$key\" are " +
                    "${trust.expectedProviders.joinToString()}. THE DECLARED CLASS HAS NOT BEEN LOADED: the descriptor " +
                    "was read as text out of the archive, before any classloader was given this jar, " +
                    "so no static initialiser and no constructor from it has run",
            )
        }

        logger.log(
            System.Logger.Level.DEBUG,
            "Validated module \"$key\" (${coordinate.gav}): $entriesRead entries read from $jar in " +
                "${(System.nanoTime() - startedAt) / NANOS_PER_MILLISECOND} ms; sha256=$actualDigest " +
                "matches the recorded digest and the artifact declares " +
                "${trust.expectedProviders.joinToString()}",
        )
    }

    /**
     * The provider class names [jar]'s own SPI descriptor declares, parsed by `ServiceLoader`'s file
     * rules: everything from a `#` to the end of the line is a comment, surrounding whitespace is
     * insignificant, and blank lines are ignored.
     *
     * Parsed here rather than delegated to `ServiceLoader` for the reason pass 4 exists at all:
     * `ServiceLoader` answers the question by LOADING the class, and the whole point is to decide
     * whether it may be loaded. The parse is deliberately the same rules `ServiceLoader` applies, so
     * a name this accepts is the name it would act on -- a laxer parse here would let a descriptor
     * declare one class to this check and another to the loader.
     */
    private fun readDeclaredProviders(
        jar: Path,
        coordinate: Coordinate,
        key: String,
        location: String,
    ): List<String> =
        try {
            ZipFile(jar.toFile()).use { archive ->
                val entry = archive.getEntry(PROVIDER_DESCRIPTOR_RESOURCE)
                    // Unreachable: the presence check above has already run and thrown. Stated rather
                    // than asserted with `!!`, so a future reordering fails with a sentence.
                    ?: throw corruptArtifact(
                        coordinate = coordinate,
                        key = key,
                        location = location,
                        copy = jar,
                        detail = "its $PROVIDER_DESCRIPTOR_RESOURCE vanished between the presence " +
                            "check and the read of its contents",
                        cause = null,
                        mayBeAPublishInFlight = false,
                    )
                archive.getInputStream(entry).use { stream ->
                    stream.readBytes()
                        .toString(StandardCharsets.UTF_8)
                        .lineSequence()
                        .map { line -> line.substringBefore('#').trim() }
                        .filter(String::isNotEmpty)
                        .toList()
                }
            }
        } catch (unreadable: IOException) {
            throw corruptArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "its $PROVIDER_DESCRIPTOR_RESOURCE cannot be read " +
                    "(${unreadable.javaClass.name}: ${unreadable.message}), so the provider class it " +
                    "declares cannot be compared against the one this build recorded",
                cause = unreadable,
                mayBeAPublishInFlight = false,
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

    /**
     * The one "this is not our artifact" message, so a digest mismatch and a provider mismatch report
     * the same facts in the same order (QA finding S7-1).
     *
     * Every fact an operator needs to act is named: which module, which coordinate, where the file was
     * found, which copy was read, what was expected, what was there, what it means, and the exact
     * command that fixes the benign cause. The benign cause is worth spelling out because it is the
     * COMMON one: the backend jars are not byte-reproducible, so a compat jar and a module jar from
     * two different builds mismatch legitimately, and an operator who reads only "untrusted" will go
     * looking for an intruder rather than republishing.
     */
    private fun untrustedArtifact(
        coordinate: Coordinate,
        key: String,
        location: String,
        copy: Path,
        detail: String,
    ): ModuleArtifactUntrustedException =
        ModuleArtifactUntrustedException(
            "The jar for module \"$key\" is NOT THE ARTIFACT THIS BUILD PRODUCED and has not been " +
                "loaded: $detail. Coordinate: ${coordinate.gav}. Location searched: $location. Copy " +
                "read: $copy. This is refused rather than retried -- intact bytes read the same way " +
                "every time, so there is nothing transient here. Two causes, in order of likelihood: " +
                "(1) the clojure-compat jar and the shaded module jar it pins came from DIFFERENT " +
                "builds. The backend jars are not byte-reproducible, so the recorded digest identifies " +
                "one build's artifact rather than any build of the same sources; republish both " +
                "together with `bb backend-publish` " +
                "(cd backend && ./gradlew publishToMavenLocal) and retry. (2) the artifact at that " +
                "location has been replaced. If a republish does not resolve it, treat the location as " +
                "compromised: verify the release artifact against its `.sha256` sidecar, and note that " +
                "this check pins the MODULE artifact against this compat artifact -- an attacker who " +
                "can rewrite the compat jar or the release uberjar itself rewrites the expectation too."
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
         * The `ModuleHandler` implementation(s) the artifact serving [routePrefix] is allowed to
         * declare, as this compat artifact's trust manifest records it -- exactly one in production
         * (QA finding S7-1).
         *
         * `RingEntryPoint` asserts the provider `ServiceLoader` selected against this, before `init`
         * and before any `handle`. That assertion is defence in depth and is deliberately NOT the
         * primary control: by the time `ServiceLoader` has produced an instance, the class has been
         * loaded and its static initialiser has run, so the check that actually prevents execution is
         * the descriptor comparison [ModuleArtifactLocator] performs on the zip. This exists because
         * the two are reached by different paths -- a caller that hands a loader a jar directly
         * (`ModuleClassLoader(url)`, every unit test, any future embedding) bypasses the locator
         * entirely, and a mounted module should not be one class name away from being unverified.
         *
         * `internal`: it is a compat-internal contract between two files of this module, not part of
         * the SPI a ported module may call (AAP 0.2.4 fixes that at eight types, and this is not one).
         *
         * @throws ModuleArtifactUntrustedException if no provider is recorded for that prefix.
         * @throws ModuleArtifactNotFoundException if the manifest is absent or unreadable.
         */
        internal fun expectedProvidersFor(routePrefix: String): List<String> {
            val key = ModuleArtifactLocator.moduleKey(routePrefix)
            return ModuleArtifactLocator.trustFor(key, routePrefix).expectedProviders
        }

        /**
         * Sweeps [directory] of the private copies abandoned by JVMs that were killed rather than
         * shut down, and reports what it did (QA finding #3).
         *
         * The seam the compat test suite drives, for one reason that is a safety requirement rather
         * than a convenience: the production sweep looks in `java.io.tmpdir`, which on a developer
         * machine or a CI agent is shared with processes the suite knows nothing about, so a test must
         * be able to act on a directory it created and planted itself. Every rule is a parameter, so
         * the clock, this JVM's own boundary, the retained set and the live-holder probe are all
         * stated by the caller rather than observed.
         *
         * `internal`, exactly like [ModuleTrustAnchor]: only `:clojure-compat`'s own `main` and `test`
         * compilations can see it. It is not part of the eight-type SPI a ported module may reference
         * (AAP 0.2.4), and `:module-verification` cannot reach it either, which is why the packaging
         * gate keeps exercising the production entry point instead.
         *
         * @param directory the directory to examine; nothing outside it is read or written.
         * @param staleBefore a candidate must have been last modified strictly before this instant.
         * @param ownedSince entries modified at or after this instant are treated as this JVM's own.
         * @param retain absolute paths that must survive whatever their age.
         * @param holders the live-holder probe; `null` from it means "cannot tell", never "nobody".
         */
        internal fun sweepStalePrivateCopies(
            directory: Path,
            staleBefore: Instant,
            ownedSince: Instant,
            retain: Set<Path>,
            holders: () -> Set<Path>?,
        ): PrivateCopySweepReport =
            ModuleArtifactLocator.sweepStalePrivateCopies(directory, staleBefore, ownedSince, retain, holders)

        /**
         * The once-per-JVM gate in front of the sweep, over [directory].
         *
         * @return what the sweep did, or `null` when this JVM has already swept -- which is the whole
         *   contract: a second module mounting, or a retry inside [locateModuleArtifact], must not
         *   walk the temporary directory again.
         */
        internal fun sweepStalePrivateCopiesOnce(directory: Path): PrivateCopySweepReport? =
            ModuleArtifactLocator.sweepStalePrivateCopiesOnce(directory)

        /** The staleness threshold the production sweep applies, so a test states no policy of its own. */
        internal fun stalePrivateCopyMinimumAge(): Duration = ModuleArtifactLocator.stalePrivateCopyMinimumAge()

        /** The prefix every private copy carries, so a test plants a file production would recognise. */
        internal fun privateCopyPrefix(): String = ModuleArtifactLocator.privateCopyPrefix()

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

