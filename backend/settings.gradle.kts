// =====================================================================================
// backend/settings.gradle.kts
// The Gradle build of the additive Kotlin/JVM `bookmarks` port
// =====================================================================================
//
// WHAT THIS BUILD IS
// -------------------------------------------------------------------------------------
// A Gradle 9.5.1 build carrying the three Kotlin modules of the bookmarks port:
// `clojure-compat`, `bookmarks` and `module-verification`. This is the first file Gradle
// evaluates, and it does exactly three things -- fixes the repository policy, names the
// build, and declares the modules. Everything else is a build script's job.
//
// ADDITIVE, NEVER AUTHORITATIVE
// -------------------------------------------------------------------------------------
// This tree sits BESIDE the existing tools.deps build; it does not replace, wrap or
// re-version it. `deps.edn` remains the authority for the retained Clojure backend --
// its `:paths ["src" "resources"]`, its dependency versions and its aliases are all
// untouched. Nothing here reads or reaches into `src/`, `test/`, `enterprise/` or
// `modules/`: every `include` below names a directory inside `backend/`, and there are no
// composite builds. The Clojure application keeps building and running exactly as before
// whether or not Gradle has ever been invoked.
//
// RESOLUTION IS MAVEN CENTRAL ONLY, AND THIS FILE IS WHERE THAT BECOMES MECHANICAL
// -------------------------------------------------------------------------------------
// The port request requires that all new dependencies -- Kotlin, Spring Boot, Exposed --
// resolve from Maven Central. A version catalog cannot declare a repository and a build
// script deliberately declares none, so this file is the only place that requirement can
// be enforced rather than merely intended: `mavenCentral()` and nothing else, in BOTH
// `pluginManagement` and `dependencyResolutionManagement`, with
// `RepositoriesMode.FAIL_ON_PROJECT_REPOS` so no module can add a second origin later.
//
// THIS FILE'S BYTES ARE PART OF THE PUBLISHED COORDINATE
// -------------------------------------------------------------------------------------
// `backend/build.gradle.kts` hashes this file's content -- along with the other build
// scripts, the version catalog, the wrapper properties and every module source -- into
// the publication version `0.0.0-<git-describe>-<sha256-12>`, which `deps.edn` then names
// literally and CI recomputes. So nothing machine-specific, user-specific or
// time-dependent may ever appear below: two checkouts on two machines must produce
// byte-identical content, and a deliberate edit here MOVES the published coordinate and
// requires the matching `deps.edn` rewrite in the same commit.
//
// Nothing here is sensitive. Every URL this build reaches is public and unauthenticated,
// and building or running the pilot locally needs no login material of any kind.

// =====================================================================================
// 1. Plugin resolution -- Maven Central only
// =====================================================================================
//
// Gradle resolves plugin MARKERS (`<id>:<id>.gradle.plugin:<version>`) from the
// repositories declared here, not from the ones declared for dependencies, so the policy
// has to be stated twice. This block must come first: Gradle rejects a settings script
// that declares `pluginManagement` after other statements.
//
// The four plugins the tree applies -- `org.jetbrains.kotlin.jvm` and
// `org.jetbrains.kotlin.plugin.spring` at 2.3.20, `com.gradleup.shadow` at 9.6.1 and
// `io.gitlab.arturbosch.detekt` at 1.23.8 -- all publish their markers to Central. That
// was verified from a COLD cache rather than assumed: with an empty Gradle user home and
// only this repository declared, all four marker POMs are fetched from
// https://repo.maven.apache.org/maven2/ and the build succeeds, so no
// `resolutionStrategy { eachPlugin { ... } }` mapping to a module coordinate is needed.
// Were a future marker absent from Central, that mapping -- not a second repository --
// is the remedy.
//
// `gradlePluginPortal()` is deliberately ABSENT, and its absence is the point: it is the
// default a plugin author expects, so adding it back is the single easiest way to undo
// the Central-only guarantee that this pilot asserts and verifies.
//
// The build TOOL itself is the one acknowledged exception, and it is not resolved here.
// No Gradle distribution has ever been published to Maven Central, so Gradle 9.5.1
// arrives as a vendor distribution through the committed wrapper, pinned by
// `distributionUrl` plus `distributionSha256Sum` in
// `gradle/wrapper/gradle-wrapper.properties`. The Central-only requirement governs the
// dependency graph this build resolves; the checksum-pinned wrapper covers the tool.
pluginManagement {
    repositories {
        mavenCentral()
    }
}

// =====================================================================================
// 2. Dependency resolution -- Maven Central only, and no module may add another
// =====================================================================================
//
// `FAIL_ON_PROJECT_REPOS` turns the repository policy from a convention into a build
// failure. Without it, any module could quietly add `mavenLocal()`, Clojars or a mirror
// and resolve something this build has never seen -- and it would work, silently, until
// another machine tried it. With it, a project-level `repositories { }` block fails
// configuration outright and names the offending project -- verified by adding one and
// watching it be rejected, because a policy nobody has seen reject anything is not a
// control:
//
//     Build was configured to prefer settings repositories over project repositories but
//     repository 'MavenLocal' was added by build file 'module-verification/build.gradle.kts'
//
// It fails that early -- during configuration, on a task as innocuous as `projects` --
// rather than at resolution time, so a stray repository never gets as far as serving a
// dependency. None of the four build scripts declares one today, and this setting is what
// keeps that true; the publishing repositories in `clojure-compat` and `bookmarks` are a
// different mechanism and are unaffected, which is why `publishToMavenLocal` still works.
//
// CLOJARS IS DELIBERATELY ABSENT. This looks like an oversight in a repository whose
// Clojure dependencies mostly come from Clojars, and it is not: the only retained-Clojure
// artifact this build compiles against is `org.clojure:clojure` (1.12.3, mirroring
// `deps.edn`, `compileOnly` in `clojure-compat` alone), which is on Central; and the
// retained-Clojure TEST classpath -- Toucan 2, the Metabase `src`/`test` trees, the JDBC
// drivers -- is supplied by shelling out to `clojure -Spath`, at the versions `deps.edn`
// already pins, rather than resolved by Gradle at all. Central alone therefore suffices.
//
// For the same reason none of `deps.edn`'s own `:mvn/repos` entries is mirrored here:
// `metabase-maven-downloads`, `redshift` and `opensaml` exist for the Athena, Redshift and
// SAML artifacts, and this build resolves none of them.
//
// THE VERSION CATALOG is picked up by CONVENTION from `gradle/libs.versions.toml`,
// relative to this settings file, and bound as the `libs` accessor -- which is the name
// `backend/build.gradle.kts` uses through `alias(libs.plugins.*)` and
// `backend/module-verification/build.gradle.kts` looks up as `find("libs")`. Verified on
// Gradle 9.5.1 in this tree, so no explicit `versionCatalogs { create("libs") { ... } }`
// block is declared: it would restate the default and give the catalog's location two
// sources of truth. Every third-party version lives in that catalog and nowhere else.
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)

    repositories {
        mavenCentral()
    }
}

// =====================================================================================
// 3. Build identity
// =====================================================================================
//
// Read by `clojure-compat`, which validates that the project group has been set to the
// backend group rather than left at Gradle's default -- a default it detects by comparing
// against this very name. Renaming this therefore weakens that check, on top of moving
// the publication coordinate.
rootProject.name = "metabase-backend"

// =====================================================================================
// 4. Modules -- foundational first
// =====================================================================================
//
// Three modules, declared uniformly. Each name is load-bearing beyond this file:
// `bookmarks` and `module-verification` both reference `project(":clojure-compat")` by
// path, and `backend/build.gradle.kts` keys its one-seam exemptions off the names
// `clojure-compat` and `module-verification`. A rename here breaks all three scripts.
//
// Order is foundational first -- it does not drive Gradle's execution, which follows the
// dependency graph, but it is the order in which the tree reads.

// The interop facade and host adapter, and the only module that may name a Clojure type:
// the boundary facade, the Ring entry point, the scope guard and the child-first
// classloader. Parent classpath, ordinary POM, `org.clojure:clojure` compileOnly plus
// kotlin-stdlib and nothing more.
include("clojure-compat")

// The ported module: the four `/api/bookmark` endpoints on Spring Boot with Exposed over
// the six bookmark tables, shaded into one no-transitive-dependency artifact and loaded
// child-first so its Jakarta Servlet 6.1 never meets Jetty EE9's 5.0 on the parent
// classpath. `org.clojure:clojure` is deliberately absent from its configurations.
include("bookmarks")

// Verification against the SHADED artifact, which is why it is a separate module rather
// than another test source set: a test living in `bookmarks` would compile against that
// module's own output and resolve Spring from Gradle's parent-loaded configurations, so it
// would pass while proving nothing about the packaged jar. This module must never see the
// bookmarks main output.
include("module-verification")

// =====================================================================================
// Adding a second ported module -- the scaffolding claim, kept checkable
// =====================================================================================
//
// The pilot claims this tree is reusable scaffolding, and the concrete form of that claim
// is: a second ported module is ONE `include(...)` line here plus ONE line in the
// generated `metabase/compat/modules.properties` manifest. That holds only while the
// includes stay declarative and uniform, so there is deliberately no per-module
// special-casing above -- no `project(...)` fix-ups, no conditional includes, no
// `projectDir` overrides. `backend/build.gradle.kts` applies the shared conventions by
// iterating `subprojects` and derives the ported-module set by name, so a new module is
// picked up with no edit here beyond its own line.
//
// What a second module still has to add lives outside this file: its own authorization
// vocabulary on the facade, since `TargetKind` and `AccessResult` are bookmarks' targets
// rather than a general set. The build, loader, entry point, scope guard and Ring
// conversion are what carry over unchanged.
//
// =====================================================================================
// Deliberately absent -- do NOT "fix" this file by adding any of these
// =====================================================================================
//
// gradlePluginPortal(), Clojars, JitPack, or any mirror or S3 repository
//     Each would break the Central-only guarantee that section 1 asserts and that the
//     pilot's validation verifies from a cold cache. A marker missing from Central is
//     mapped to its module coordinate via `pluginManagement { resolutionStrategy { } }`
//     instead; none of the four needs it.
//
// org.gradle.toolchains.foojay-resolver-convention, or any toolchain resolver
//     It provisions JDKs from a third download origin, which is neither Central nor the
//     pinned distribution. `backend/gradle.properties` sets
//     `org.gradle.java.installations.auto-download=false` precisely so the externally
//     provisioned Temurin 25.0.3+9.0.LTS -- `mise` locally, `prepare-backend` in CI -- is
//     the only JDK used, and a missing one fails loudly instead of being papered over.
//     A resolver applied here would re-enable exactly what that setting turns off.
//
// includeBuild(...)
//     No composite build. The retained Clojure application is not a Gradle build and must
//     not be modelled as one; the handoff between the two is a published artifact and a
//     coordinate in `deps.edn`, not a build inclusion.
//
// A fourth module
//     The tree is three modules by design. `module-verification` exists because the
//     shaded artifact has to be tested from outside the module that produces it; nothing
//     else in this pilot needs a project of its own.
//
// enableFeaturePreview(...) and typesafe project accessors
//     Nothing in the tree uses `projects.*` accessors -- all four scripts reference
//     `project(":clojure-compat")` by path -- so no preview is required, and enabling one
//     unnecessarily would change generated accessors for everyone at once.
//
// Configuration-cache or daemon settings
//     `backend/gradle.properties` owns build-execution knobs and records why the
//     configuration cache stays off: the root script establishes identity and the test
//     host at configuration time. A per-invocation choice such as `--no-daemon` belongs
//     on the command line.
