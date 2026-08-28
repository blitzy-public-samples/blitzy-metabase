# Metabase Kotlin/JVM backend pilot (`backend/`)

This tree is a **fidelity pilot**: it ports Metabase's `bookmarks` module — four `/api/bookmark`
endpoints over six bookmark tables — from Clojure to Kotlin/JVM on Kotlin 2.3.20, Gradle 9.5.1,
Spring Boot 4.1.0 and Exposed 1.3.0, while every other backend module stays Clojure and unmodified.
It is **additive**: Gradle sits beside tools.deps, `deps.edn`'s `:paths ["src" "resources"]` is
untouched, and no existing `deps.edn` dependency is added, removed or re-versioned. Success here is
proof that the Kotlin + Exposed + Spring Boot stack can be built, tested and made to interop cleanly
with the retained Clojure core on one real module — it does **not** by itself address the Clojure
hiring-pool objective that motivates the wider migration.

This file is the pilot's only documentation surface. Nothing under [`docs/`](../docs) describes the
bookmarks module's internals, so nothing there was updated.

---

## 1. Prerequisites

Everything below is provisioned by `mise install` from the repository's own
[`mise.toml`](../mise.toml); the versions are that file's, not this one's.

| Tool | Version | Why this exactly |
| --- | --- | --- |
| JDK | Temurin **25.0.3+9.0.LTS** | [`mise.toml`](../mise.toml) pins it. `backend/gradle.properties` sets `org.gradle.java.installations.auto-download=false`, so Gradle will **not** fetch a JDK — this one must be present. `jvmToolchain(25)` selects by *major* version only, so exactness comes from the provisioned JDK. |
| Gradle | **9.5.1** | Committed wrapper only, with `distributionSha256Sum` pinned in `gradle/wrapper/gradle-wrapper.properties`. Never install Gradle separately; use `./gradlew`. |
| Clojure CLI | **1.12.0.1488** | The command-line tool, per [`.github/actions/prepare-backend/action.yml`](../.github/actions/prepare-backend/action.yml). Distinct from the Clojure **runtime** 1.12.3 that [`deps.edn`](../deps.edn) pins and that `gradle/libs.versions.toml` mirrors. |
| Babashka | **1.12.212** | Drives `./bin/mage`, including the publish task below. |
| Node | **22.13.1** | Needed for `generate-openapi` and `lint-openapi`. |
| Bun | `>=1.0.0` | [`package.json`](../package.json) states a floating lower bound and takes the version from there. This pilot does not narrow it. |
| Container runtime | Classic Docker or OrbStack | Only for the PostgreSQL and MySQL test legs. **podman and rootless Docker are unsupported.** |

**No secrets or credentials are needed to build or run this pilot locally.** The Kotlin module never
reads connection settings: it receives a `javax.sql.DataSource` from the host at initialization and
borrows the existing application-database connection. The only credentials that appear anywhere in
this document are the local, throwaway container ones already published in `deps.edn`'s `:db/*`
aliases.

A JDK-21 installation is additionally useful — not for compiling, but for running Detekt. See
[§2](#2-build-and-publish).

### Verifying anything in a browser additionally needs the built frontend

Nothing in this pilot depends on the frontend: the Gradle suites, both Clojure legs, `curl` against
`/api/bookmark` and the OpenAPI gates all pass on a checkout that has never run a JS build. Loading a
**page**, though, does — `resources/frontend_client/index.html` and `resources/frontend_client/app/dist/`
are generated output, ignored by [`.gitignore`](../.gitignore), and
`metabase.server.routes.index/load-template` resolves `index.html` as a classpath resource per request.
Absent, every HTML route answers **HTTP 500** while `/api/health` and every `/api/*` route keep
answering normally, which makes the failure easy to misread as a routing or module-loading defect. It
is neither. Produce the artifacts once per checkout, before any browser or Cypress run:

```bash
CI=true bun install --frozen-lockfile   # pinned, non-interactive; package.json's own dependency set
bun run build:cljs                      # shadow-cljs -> target/cljs_dev
bun run build:js                        # rspack     -> resources/frontend_client/index.html + app/dist/
```

`build:js` consumes `build:cljs`'s output, so run them in that order. Neither has any relationship to
`./bin/mage backend-publish` ([§2](#2-build-and-publish)), which produces the Kotlin artifacts and is
required whether or not you ever load a page. An already-running instance needs no restart: the 500 is
a failed per-request lookup rather than a cached one, so the next request serves the built entrypoint.

### Pinned versions

Every third-party version this tree uses is declared once, in
[`gradle/libs.versions.toml`](gradle/libs.versions.toml). A version literal inlined in a build script
is a defect.

| Component | Version | Note |
| --- | --- | --- |
| Kotlin | 2.3.20 | Request pin. **Not self-enforcing:** Spring Boot 4.1.0 *manages* 2.3.21, and a catalog entry is not a constraint — `strictly("2.3.20")` constraints in `build.gradle.kts` are what make it stick. |
| Spring Boot | 4.1.0 | Request pin. Manages Spring Framework **7.0.8**. |
| Exposed | 1.3.0 | Request pin. `exposed-core`, `-jdbc`, `-java-time`; the DSL only, no DAO, and neither Spring integration module — both target the wrong Spring generation. |
| Gradle | 9.5.1 | Request pin. A vendor distribution, deliberately **not** catalogued: it has no Maven coordinate. |
| Clojure | 1.12.3 | *Mirrors* [`deps.edn`](../deps.edn); `compileOnly`, in `clojure-compat` only. |
| jackson-module-kotlin | 3.1.5 | Group `tools.jackson.module` — Jackson **3**. `spring-boot-webmvc` does not bring Jackson, so this and `spring-boot-jackson` are declared explicitly. **Not** a request pin, and deliberately ahead of the 3.1.4 Spring Boot 4.1.0 manages: 3.1.4 is affected by CVE-2026-59889 / GHSA-5gvw-p9qm-jgwh, fixed in 3.1.5. Boot stays at its own pinned 4.1.0, so `strictly("3.1.5")` constraints on `jackson-databind`, `jackson-core` and this module are what make the upgrade stick. |
| Jakarta Servlet API | 6.1.0 | A **runtime** dependency of the shaded module, not `compileOnly`: the child loader must physically carry it. |
| Shadow | 9.6.1 | Produces the single no-transitive-dependency module artifact. |
| Detekt | 1.23.8 | In-editor feedback only, not a gate. |

The evidence for a pin is **resolution**, not declaration:

```bash
cd backend
./gradlew :bookmarks:dependencies --configuration runtimeClasspath
```

The shaded module's own POM is intentionally empty — it declares **no** dependencies, or Spring and
Servlet 6.1 would reappear on the parent classpath — so that POM is not evidence of anything.
`clojure-compat` publishes an ordinary POM, declaring `kotlin-stdlib` and `kotlin-reflect` at 2.3.20,
and is checked directly.

---

## 2. Build and publish

```bash
cd backend
./gradlew build            # compile, test, Detekt, the three seam checks, licence inventory
./gradlew check            # verification only
./gradlew publishToMavenLocal
```

### The Gradle build cache is off, and that is a security setting

`gradle.properties` sets `org.gradle.caching=false`. It was `true` as a pure speed measure until
2026-08-27, when QA finding S8-2 established that the pinned Kotlin Gradle Plugin 2.3.20 is inside the
affected range of CVE-2026-53914 / GHSA-r937-wjx7-w2jp — unsafe deserialization of build-**cache
metadata**, which executes code in the build JVM. The plugin version cannot move here: Kotlin 2.3.20 is
one of the four versions the port request pins, and the only fixed releases (2.4.20-Beta1 onwards) are
pre-stable, with the latest stable 2.4.10 still affected.

So the removable half of the exposure is removed: with no cache there is no cache entry to deserialize.
No remote cache node is configured anywhere in this tree, and cache metadata from any outside origin
must never be restored — including by passing `--build-cache` for a one-off. What is given up is
wall-clock time on repeated builds; no gate, no test and not the content-derived publication version
depends on it. **A human must schedule** the upgrade to a stable Kotlin ≥ 2.4.20 — coherently across
`[versions].kotlin`, the `strictly("2.3.20")` constraints in `build.gradle.kts` and the Scope A audit's
literal expectations — and only then re-enable caching. The same instruction is written above the
setting in `gradle.properties`, so it survives without this document.

### Detekt cannot run on a JDK 25 daemon

Detekt 1.23.8 — the pinned version, and its newest release — embeds `intellij-core`, whose
`JavaVersion.parse` throws `IllegalArgumentException: 25.0.3` when it inspects the running JVM. The
Gradle plugin has no process isolation, so the analysis always happens inside the daemon. Either run
the daemon on JDK 21 while still compiling for 25:

```bash
JAVA_HOME=/path/to/jdk-21 ./gradlew \
  -Dorg.gradle.java.installations.paths=/path/to/jdk-25,/path/to/jdk-21 \
  build
```

or stay on JDK 25 and skip the task, which costs only in-editor feedback and no gate
(see [§7](#7-the-seam-and-how-it-is-enforced)):

```bash
./gradlew build -x detekt
```

Both forms were exercised for this document; the JDK-21-daemon form runs `:clojure-compat:detekt` and
`:bookmarks:detekt` and still produces class files targeting JVM 25.

What Detekt reports on the JDK-21 path is default-ruleset *threshold* findings, and as this document
was written the whole list was ten, none in `clojure-compat`:

| Rule | Where | Why it is accepted |
| --- | --- | --- |
| `LargeClass` ×5 | `BookmarkControllerTest`, `BookmarkServiceTest`, `BookmarkResultNormalizerTest`, `DialectTest`, `BookmarkDifferentialResponseTest` | One executable home per retained assertion and per parity scenario (AAP §0.9.1.1, §0.9.1.2). Splitting them would fragment the assertion-level mapping in [`bookmarks/PARITY.md`](bookmarks/PARITY.md). |
| `TooManyFunctions` | `BookmarkValidationErrors` | It mirrors the retained Malli error envelope field by field, which §0.10.2 requires be reproduced from captured baselines. |
| `LongParameterList` ×3 | `Capture`, `Normalized`, `FixtureSpec` in the differential harness | Data holders for one captured response, one normalized response and one fixture row; collapsing a field into a bag would hide what each comparison treatment reads. |
| `CyclomaticComplexMethod` | `timestampShape` | The per-engine `created_at` lexical classifier — one branch per shape §0.10.2 compares. |

Everything mechanically fixable was fixed rather than accepted: a `ReturnCount` on the facade's
three-valued decision, two `LongMethod`s on `@TestFactory` bodies that inlined their case lists, a
`LongParameterList` on a test row builder and thirteen `MaxLineLength`s. The exact list still moves
with the code, so read it from the run rather than from here. They are advisory:
every Detekt task runs with
`ignoreFailures = true`, the generated configuration switches on exactly one rule of its own
(`ForbiddenImport`, the seam rule), and the enforcing controls are the three tasks in
[§7](#7-the-seam-and-how-it-is-enforced). The class and method sizes are a direct consequence of the
plan — one executable home for each of the 36 retained assertions and each of the 342 facade parity
cases (AAP §0.9.1.1, §0.9.1.2) — so they are accepted rather than split or suppressed. List them for
yourself with the JDK-21 command above; the reports also land in `<module>/build/reports/detekt/`.

### The one deprecation warning this build emits

Every invocation ends with:

```text
Deprecated Gradle features were used in this build, making it incompatible with Gradle 10.
```

It comes from the pinned Detekt plugin, not from anything in this tree. `--warning-mode all` names the
call — `ReportingExtension.file(String)`, [removed in Gradle
10](https://docs.gradle.org/9.5.1/userguide/upgrading_version_9.html#reporting_extension_file) — and
`--stacktrace` attributes it to `io.gitlab.arturbosch.detekt.DetektPlugin.apply(DetektPlugin.kt:28)`,
reached from the `apply(plugin = "io.gitlab.arturbosch.detekt")` convention in
[`build.gradle.kts`](build.gradle.kts). Reproduce with:

```bash
./gradlew --warning-mode all --stacktrace help
```

No authored `.kts` in this tree touches `ReportingExtension`, so there is nothing here to fix. The two
things that would silence it are both worse: bumping Detekt deviates from the version AAP §0.6.1 pins,
and dropping the plugin removes the in-editor seam feedback and would make `-x detekt` above an unknown
task. It is recorded here because the acceptance gate treats an unexplained new warning as blocking —
this one is explained, attributed and confined to Gradle's own deprecation channel.

### `./bin/mage backend-publish` is a prerequisite of the Clojure entry points

```bash
./bin/mage backend-publish                              # wraps ./gradlew publishToMavenLocal
./bin/mage backend-publish -- --offline --no-daemon      # everything after -- goes to Gradle verbatim
```

`bb backend-publish` is the same task and works identically. On a clean checkout run it **before**
any of these:

```bash
clojure -M:run
bin/test-agent
./bin/mage
bun run generate-openapi
```

Two facts make it mandatory rather than advisory. [`deps.edn`](../deps.edn) now carries a top-level
`metabase.backend/clojure-compat` coordinate, so every Clojure invocation resolves the facade while
building its basis — and it does that *before* any CI hook could run. And
`metabase.compat.RingEntryPoint` is named in an `(:import …)` form in
[`src/metabase/api_routes/routes.clj`](../src/metabase/api_routes/routes.clj), so the class must
resolve **regardless of which arm of the rollback `if` is taken**; selecting the Clojure
implementation does not make the artifact optional.

Publication targets the **local Maven repository**, and on an unconfigured machine that is
`~/.m2/repository` for both halves of the handoff: tools.deps resolves the `clojure-compat` coordinate
from there while building a basis — which is why no `:mvn/repos` entry is needed for it — and
`metabase.compat.ModuleClassLoader` resolves the shaded bookmarks jar from there at runtime. **That
default is the supported arrangement**, and it needs no flag, no environment variable and no argument.

#### Publishing somewhere other than `~/.m2/repository`

It can be done, but it is **not one switch**, and the switch that looks obvious is the one that does
not work. Three consumers read three different things, and a custom repository only works when all
three are set:

| Consumer | What it reads | Command that was verified |
| --- | --- | --- |
| Gradle, publishing | the `maven.repo.local` **system property** | `GRADLE_OPTS=-Dmaven.repo.local="$M2" ./bin/mage backend-publish` — Babashka consumes `-D` arguments itself, so pass them through `GRADLE_OPTS` |
| tools.deps, building a basis | **`:mvn/local-repo` in the deps map** — never a system property | `clojure -Sdeps '{:mvn/local-repo "…"}' -M:run`, or `export CLJ_CONFIG=…` pointing at a directory whose `deps.edn` is `{:mvn/local-repo "…"}` — that form applies to *every* `clojure` invocation, including the ones whose argv you do not control (`bin/test-agent`, `./bin/mage`, `bun run generate-openapi`). `CLJ_CONFIG` relocates the whole user config directory, so a personal `~/.clojure/deps.edn` stops applying; copy across anything you rely on |
| `ModuleClassLoader`, at runtime | the `maven.repo.local` **system property**, in the server JVM | `clojure -J-Dmaven.repo.local="$M2" -M:run` |

End to end, with `M2` pointing anywhere you like:

```bash
export M2=/path/to/m2 CLJ_CONFIG=/path/to/clj-config
mkdir -p "$M2" "$CLJ_CONFIG" && printf '{:mvn/local-repo "%s"}\n' "$M2" > "$CLJ_CONFIG/deps.edn"

GRADLE_OPTS=-Dmaven.repo.local="$M2" ./bin/mage backend-publish   # publishes into $M2
clojure -J-Dmaven.repo.local="$M2" -M:run                         # basis from $M2 (CLJ_CONFIG), module from $M2 (-J-D)
```

Two things a reader would otherwise assume, and neither holds:

- **A Java system property does not redirect the basis.** `-J-Dmaven.repo.local=…` sets the property
  *inside* the JVM tools.deps launches; the local repository it resolves *from* is decided before that,
  and only `:mvn/local-repo` moves it. Point the property at a repository that holds the coordinate
  while leaving `:mvn/local-repo` alone and resolution goes to Maven Central instead and fails with
  `Could not find artifact metabase.backend:clojure-compat:jar:… in central`, which names neither the
  property nor the reason. This was the earlier revision's advice and it was wrong.
- **An isolated `HOME` is not a substitute.** On Linux the JVM takes `user.home` from the account's
  passwd entry, not from `$HOME`, so `HOME=/somewhere clojure …` still resolves out of the real
  `~/.m2/repository` — measured: with `HOME` overridden, `java -XshowSettings:properties` still reported
  the account's own home and the resulting `-Spath` was rooted there.

Because a fresh repository starts empty, the first project basis built against it re-downloads
Metabase's entire dependency set. That cost, and the three levers, are why the default is what this
document uses everywhere else.

`./bin/dev-install` is deliberately **not** the hook: it prompts through `ask_yes_no` and on macOS can
launch a GUI installer, so it cannot be a build step. CI publishes from
`.github/actions/prepare-backend/action.yml`, the one action every backend-touching job already
invokes, and the release build publishes from `bin/build.sh` ahead of basis creation — the uberjar and
licence report are built from the bare `deps.edn` basis with no aliases, so nothing later can supply
the artifact.

---

## 3. Versioning and the `deps.edn` coordinate

Both publications share one version:

```text
0.0.0-<sha256-12>
```

The hash is computed at Gradle **configuration** time over the contents of every file under
`backend/*/src`, the four build scripts, `gradle/libs.versions.toml` and
`gradle/wrapper/gradle-wrapper.properties` — never from a finished jar, which would be circular.
Identical sources therefore yield an identical coordinate on any machine, and a changed source yields
a coordinate the local Maven cache has never seen. That removes the stale-jar problem without a
`-SNAPSHOT`.

```bash
cd backend
./gradlew -q printBackendVersion       # e.g. 0.0.0-e93896b64754 — moves with any hashed source
./gradlew -q printBackendVersionInputs # every file feeding the hash, one path per line
```

The first prints exactly one line, the second one path per line, and neither prints anything else, so
both are usable verbatim under `-q` in a CI check.

**tools.deps does not interpolate**, so the version appears *literally* in `deps.edn`. It is
maintained by hand — commit what `printBackendVersion` prints, alongside the source change that moved
it — and because the version is a content hash, nothing needs committing unless a `backend/` source
actually changed. The CI check recomputes the value and **fails** when it disagrees with the committed
coordinate, so a stale `deps.edn` is a build failure rather than a silent version mismatch.

### Nothing about the clone is in the version

The version is derived from file **content alone**: no `git describe`, no tag, no branch, no property
override. Two consequences, and both are the point:

- every clone publishes the same coordinate for the same sources, so the literal in `deps.edn` is
  resolvable everywhere — on a shallow CI checkout, in a fresh worktree, and in a full clone that has
  release tags reachable;
- the CI staleness check compares the **whole** string
  ([`.github/workflows/backend.yml`](../.github/workflows/backend.yml), step *Verify the deps.edn
  backend coordinate is not stale*), because there is no clone-dependent component left for it to
  tolerate. Its error message names the exact line to commit.

An earlier revision prefixed the hash with the nearest reachable tag (`git describe --tags
--abbrev=0`, sanitized, falling back to `notag`) and accepted `-PbackendVersionGitDescribe` to pin it.
That is gone, and deliberately so: no publish hook passed the property — `./bin/mage
backend-publish`, the `prepare-backend` action and `bin/build.sh` all invoke `publishToMavenLocal`
bare — so a clone with a reachable tag published `0.0.0-<tag>-<hash>` while `deps.edn` pinned
`0.0.0-notag-<hash>`, and every command in [§2](#2-build-and-publish) failed to resolve the facade
there while a tag-less CI checkout stayed green.

Documentation-only files are **not** hash inputs: `printBackendVersionInputs` lists no Markdown, so
editing this README or `bookmarks/PARITY.md` cannot move the coordinate.

---

## 4. Running the tests, on all three engines

### Two test tasks, not one filtered classpath

```bash
cd backend
./gradlew :bookmarks:test            # fast units
./gradlew :module-verification:test  # the packaged artifact
```

They are two tasks because they need two different classpaths, and serving both from one filter is
what produces a test that passes while proving nothing.

| Task | Classpath | What it is for |
| --- | --- | --- |
| `:bookmarks:test` | The module's own output plus its Gradle-resolved dependencies, parent-loaded | Controller, service, normalizer and dialect units. Fast. |
| `:module-verification:test` | The retained-Clojure classpath, plus `clojure-compat`, plus the **shaded** jar — with the bookmarks main output and its unshaded dependencies deliberately **absent** | The only place the entry point's real job is exercised: discovering and child-loading a shaded artifact. The absence of the module's own output is what makes the exercise real. It is also the only classpath on which the retained Clojure implementation and the shaded artifact can be driven side by side, which is what `BookmarkDifferentialResponseTest` does (§12). |

`:clojure-compat:test` carries the boundary-facade parity matrix, the entry-point ABI and the
classloader delegation table.

The retained-Clojure half of that classpath is read out of `deps.edn` rather than restated, by two
tasks the build already schedules: `:module-verification:test` and its classpath gate depend on both,
and every `Test` task in this build depends on the JVM-options one, so `check` runs both. **Neither
has to be run by hand** — run them only to inspect or refresh their output:

```bash
./gradlew extractClojureClasspath  # -> build/clojure-classpath.txt, from clojure -A:dev:test:ee:ee-dev -Spath
./gradlew extractClojureJvmOpts    # -> build/clojure-jvm-opts.txt
```

`:ee:ee-dev` is included because the enterprise `check-allowed-content` implementation is the
behaviour the collection-create path must match. The test **JVM options are read from `deps.edn`'s
`:dev` and `:test` aliases, in that order**, rather than restated here — `:dev` fixes the timezone,
file encoding and locale, and those are exactly what the timestamp and error-body parity comparison
measures, so `deps.edn` has to stay the single authority. (Illustrative only: `:test` contributes
run-mode, in-memory-database and Jetty-port settings.)

### Engine matrix

Engine selection is by **JVM property**, not environment variable, matching the `:db/*` aliases in
`deps.edn`. Both `-D` and `-P` forms are accepted. With neither property present the tests run on the
`:test` default, in-memory H2. **MariaDB is treated as MySQL throughout.**

The two server legs below mirror the service containers `be-gradle-check` and
`be-bookmarks-differential` declare in
[`.github/workflows/backend.yml`](../.github/workflows/backend.yml) — the same **image pin**, the same
database name and the same authentication — so a failure reproduces here rather than only on a runner.
Start them with `docker run`; [`./bin/mage start-db` is deliberately not the recipe](#why-not-binmage-start-db).

```bash
# H2 — the default, nothing to start
cd backend && ./gradlew check
```

```bash
# PostgreSQL — postgres:14-alpine, database mb_test, trust authentication: exactly be-gradle-check's service
PGPORT=5432   # any free host port on your machine; 5432 only if nothing else already has it
docker run -d --rm --name "mb-appdb-postgres-$USER" -p "$PGPORT:5432" \
  -e POSTGRES_USER=mb_test -e POSTGRES_DB=mb_test -e POSTGRES_HOST_AUTH_METHOD=trust \
  postgres:14-alpine

cd backend && ./gradlew --no-parallel --max-workers=1 check \
  -Dmb.db.type=postgres \
  -Dmb.db.connection.uri="jdbc:postgresql://localhost:$PGPORT/mb_test?user=mb_test"

docker stop "mb-appdb-postgres-$USER"   # `--rm` above means stopping it also removes it
```

```bash
# MySQL — mysql:8.0, never mysql:latest
MYPORT=3306   # any free host port; MariaDB is treated as MySQL, so it needs no leg of its own
docker run -d --rm --name "mb-appdb-mysql-$USER" -p "$MYPORT:3306" \
  --tmpfs /var/lib/mysql:rw \
  -e MYSQL_ALLOW_EMPTY_PASSWORD=true -e MYSQL_DATABASE=mb_test \
  mysql:8.0

cd backend && ./gradlew --no-parallel --max-workers=1 check \
  -Dmb.db.type=mysql \
  -Dmb.db.connection.uri="jdbc:mysql://localhost:$MYPORT/mb_test?user=root&password="

docker stop "mb-appdb-mysql-$USER"
```

MySQL takes ten to thirty seconds to accept connections after `docker run` returns; `docker logs
"mb-appdb-mysql-$USER"` ends with *ready for connections* when it is up. The `--tmpfs` is optional
locally — it is what makes a full migration chain's ~90k fsyncs free, which is why CI uses it — and
with `--rm` the data is disposable either way.

Four details in those commands are load-bearing:

- **The image tags are pinned — `postgres:14-alpine` and `mysql:8.0` — never `:latest`.** `latest` now
  resolves to MySQL 26.x, which fails by flooding the log until the job is cancelled; `app-db.yml` had
  to disable its own `mysql:latest` leg for exactly that, and the comment above `be-gradle-check`'s
  `services:` block records it. A moving tag also means the engine you reproduce a failure on is not
  the engine CI saw.
- **Quote the connection URI.** It contains `&`, which an unquoted shell reads as "run this in the
  background" — the command then appears to succeed while testing nothing.
- **`--no-parallel --max-workers=1` on every non-H2 leg, and only there.** `gradle.properties` sets
  `org.gradle.parallel=true`, so `:clojure-compat:test`, `:bookmarks:test` and
  `:module-verification:test` otherwise run as three concurrent test JVMs. On H2 that is safe — the
  `:test` alias supplies `-Dmb.db.in.memory=true`, so each JVM gets a private in-memory application
  database. Against one external server all three share it and their fixtures collide: a duplicate
  `permissions_group_id_object_key`, a `POST` that should have been denied returning a created row,
  `GET /api/bookmark` listing `[]` for a bookmark another JVM had just removed. The failing names move
  between runs, which is the signature of the contention rather than of a defect. The same two flags
  are on both server legs of `be-gradle-check` for the same reason.
- **A per-developer container name and a host port you own, with `--rm`.** Nothing here reuses a fixed
  shared name, so no command in this section can take down a database somebody else is using, and the
  container removes itself on `docker stop` rather than being left for the next run to collide with.
  Only the port in `-p` and the port in the URI have to agree.

#### Why not `./bin/mage start-db`?

It exists — `./bin/mage start-db postgres latest`, `./bin/mage start-db mysql latest` — and it is
deliberately **not** what this section uses, for two independent reasons:

- **It is version-floating.** For an application database, `latest` is passed through as the literal
  Docker tag, so it starts `postgres:latest` and `mysql:latest` — the exact tag the pinned CI services
  avoid, and the one that now resolves to a MySQL major this repository has already had to disable.
- **It is destructive.** It runs `docker kill` and `docker rm` against a **fixed** container name
  (`mb-<engine>-<version>`) before starting, with no prompt. On a shared machine that removes whatever
  is already running under that name, including another person's database mid-test.

Its containers also differ from CI's in port, database and credentials — PostgreSQL on 5433 as
`metabase`/`metabase`/`password`, MySQL on 3309 as `metabase_test`/`root` with an empty password — so a
URI copied between the two recipes will not connect. It remains useful for exploratory work against a
`deps.edn` `:db/*` alias; for reproducing a CI leg, use the commands above.

### The one Clojure file in this tree, and which Clojure gates reach it

[`clojure-compat/src/test/resources/metabase/compat/test_bridge.clj`](clojure-compat/src/test/resources/metabase/compat/test_bridge.clj)
is the only `.clj` file under `backend/`. It exists because Kotlin can invoke an `IFn` but cannot
expand a Clojure macro, so the harness needs function wrappers over `mt/with-temp`,
`mt/with-non-admin-groups-no-root-collection-perms`, the trash helper and the real session middleware
(AAP §0.7.3, §0.9.1.2).

It is **deliberately outside both repository-wide Clojure gates** — `./bin/mage kondo` and
`./bin/mage cljfmt-all` — and neither omission is an oversight:

- clj-kondo lints the roots listed in `deps.edn`'s `:kondo/all` alias — `src`, `test`,
  `enterprise/backend/{src,test}`, `bin/*` and `modules/drivers/*` — and `.cljfmt.edn`'s `:paths` is
  the same shape. Neither names `backend/`.
- Adding `backend/` to either would change `.cljfmt.edn` or the clj-kondo configuration, and neither
  is in the ten-file allow-list this change set is measured against — an eleventh changed path fails
  the no-collateral-change gate (AAP §0.9.3 C-3, and [§12](#12-gates-and-thresholds)). The gate wins
  over the lint coverage.

One gate does reach it, and it needs no configuration change to do so: the repository's `lint-staged`
pre-commit rule is keyed on the glob `**/*.{clj,cljc,cljs,bb}` rather than on `.cljfmt.edn`'s
`:paths`, so `./bin/mage cljfmt-files` and `./bin/mage fix-unused-requires` run over this file
whenever it is staged (`lint-staged.config.cjs`). It is therefore kept cljfmt-clean and
unused-require-free on every commit, even though `./bin/mage cljfmt-all --force-check` — which walks
`:paths` — never visits it. If you edit it outside a commit, run
`./bin/mage cljfmt-files backend/clojure-compat/src/test/resources/metabase/compat/test_bridge.clj`
yourself; the hook would otherwise reformat it under you at commit time, and because the file lives
under a module's `src` tree it is a **version-hash input**, so a reformat moves the published
coordinate and `deps.edn` has to be re-pinned
([§3](#3-versioning-and-the-depsedn-coordinate)).

What kondo would say if it did lint the file is known rather than guessed. Run it yourself — through
`./bin/mage kondo` **with the path given explicitly**, which is the form that works from a clean
checkout. That is not the gate: the gate form is `./bin/mage kondo` with no arguments, which walks
`:kondo/all` and still never visits this file.

```bash
./bin/mage kondo backend/clojure-compat/src/test/resources/metabase/compat/test_bridge.clj
```

It reports **14 warnings and 0 errors**, and exits **2** — clj-kondo's warnings-only status, not a
failure:

```text
…/test_bridge.clj:131:5: warning: Module api-keys should not be used in the compat module. [:metabase/modules compat :uses]
…
…/test_bridge.clj:144:5: warning: Module util should not be used in the compat module. [:metabase/modules compat :uses]
linting took 1182ms, errors: 0, warnings: 14
```

**A bare `clojure -M:kondo --lint …` on a clean checkout reports 14 *errors* as well**, and they say
nothing about this file:

```text
…/test_bridge.clj:452:5: error: Error while loading hook for metabase.test/with-temp: Could not find namespace: hooks.toucan2.tools.with-temp.
…/test_bridge.clj:452:34: error: Unresolved symbol: _
linting took 2032ms, errors: 14, warnings: 14
```

with exit status 3. clj-kondo cannot expand `mt/with-temp` until the **hook configuration its
dependencies ship** — here Toucan 2's `with-temp` hook — has been copied into `.clj-kondo/`. Without
it each of the file's seven `mt/with-temp` forms yields two diagnostics: the hook fails to load, and
the one symbol that form's binding vector introduces is then unresolved. Seven times two is the
fourteen. `./bin/mage kondo` performs that copy as a side effect — `clojure -M:kondo --copy-configs
--dependencies --lint "$(clojure -A:dev -Spath)" --skip-lint --parallel` — and remembers it by writing
an md5 of `deps.edn` to `.clj-kondo/.deps.edn.md5sum`, so it costs about a minute the first time and
nothing afterwards until `deps.edn` changes. Once it has run *once*, on any path, the bare
`clojure -M:kondo --lint <file>` form gives the same 0 errors and 14 warnings. `.clj-kondo/` is
git-ignored, so every fresh clone starts without the copied configs — which is why the same file can
lint clean for one person and report fourteen errors for the next, and why the `mage` form is the one
documented here.

The 14 warnings themselves are every one the same `:metabase/modules … :uses` module-boundary warning,
at lines 131–144, for requiring `api-keys`, `app-db`, `collections`, `initialization-status`,
`permissions`, `premium-features`, `request`, `server`, `test` (four times) and `util` (twice) from a
`metabase.compat.*` namespace. They are **correct and expected,
not defects**: the module-boundary linter's whole purpose is to stop production code reaching across
module lines, and this file's purpose is to reach across them — it composes the real
`wrap-current-user-info` and `bind-current-user` middleware and the real permission-grant helpers so
that the facade parity comparison runs under the bindings a genuine request carries, which AAP §0.7.3
requires and which reconstruction from a user id provably cannot achieve. It is a **test resource**,
never on a production classpath, and it is loaded only by `:clojure-compat:test` and
`:module-verification:test`.

The consequence to keep in mind: a change to this file is reviewed rather than linted. The Kotlin
tests that drive it are the functional gate — a broken wrapper fails
`BoundaryFacadeParityTest`'s 342 cases immediately.

---

## 5. Rollback

```bash
# serve /api/bookmark from the retained Clojure handlers
clojure -J-Dmb.bookmarks.impl=clojure -M:run
```

The property absent, or set to anything other than the exact string `clojure`, selects Kotlin.

It is a raw `System/getProperty` rather than a `defsetting` for two reasons: a setting would mean
touching the settings module, which is out of bounds for this port, and the repository already gates
behaviour this way — the `:test` alias selects its run mode, its in-memory application database and
its Jetty port through plain `-D` properties.

This same switch is the differential-parity baseline leg: one CI job exercises both implementations,
once with the property and once without, and the job runs **once per application database** — H2,
PostgreSQL and MySQL (`be-bookmarks-differential` in
[`.github/workflows/backend.yml`](../.github/workflows/backend.yml), a matrix over the engine, with
the two legs of an engine always run against the same database). Three engines matter here rather
than only in the Kotlin suite, because the engines differ exactly where the comparison is sharpest:
`created_at` is zoned on PostgreSQL and H2 and naive on MySQL, and MySQL sorts NULLs first under the
plain `ASC` the ordering join emits there. **Rollback is therefore verified on every build, on every
engine, rather than assumed.**

Under both settings the route resolves behind the same `+auth` wrapper, passes through the same
[route error boundary](#the-route-error-boundary), and reports the same three paths and the same four
operationIds — `get-api-bookmark`, `put-api-bookmark-ordering`, `post-api-bookmark-model-id` and
`delete-api-bookmark-model-id`.

---

## 6. Architecture

The Kotlin module runs **in the same JVM** as the retained Clojure application, on the **same request
thread**, behind the **same `+auth` wrapper**, at the **same route prefix**, against the **same
connection pool** — but in **its own child-first classloader**. One port, one authentication path, one
pool.

```text
Jetty 12 + Ring stack  ->  session middleware (binds *current-user-id*)
                       ->  api_routes/routes.clj route-map
                       ->  +auth
                       ->  RingEntryPoint.errorBoundary   (both implementations)
                       ->  RingEntryPoint      (clojure-compat, parent classpath)
                       ->  ScopeGuard          (per matched operation)
                       ->  Ring map -> HostRequest
                       ->  [child-first loader] BookmarksModule -> Spring DispatcherServlet
                       ->  BookmarkController -> BookmarkService -> Exposed repositories
                                                               \-> BoundaryFacade -> retained Clojure
```

### The route error boundary

`RingEntryPoint.errorBoundary` wraps **both** implementations, immediately inside `+auth`, on both
arms of the rollback switch:

```clojure
"/bookmark" (+auth (if (= "clojure" (System/getProperty "mb.bookmarks.impl"))
                     (RingEntryPoint/errorBoundary (->handler 'metabase.bookmarks.api) "/bookmark" "clojure")
                     (RingEntryPoint/errorBoundary (RingEntryPoint/ringHandler "/bookmark") "/bookmark" "kotlin")))
```

It exists because an *unhandled* failure on this route disclosed too much to the client and too little
to the operator. The retained `mw.exceptions/api-exception-response` falls to its last branch —
`Throwable->map` merged with the whole ex-data — for any throwable that carries no `:status-code`, and
`server.settings/hide-stacktraces` is off by default; measured on this route, that produced a
19.5 KB body from the Kotlin implementation (stack trace, `via`, `cause`, the table name, the Exposed
and PostgreSQL class names, the `jakarta.servlet` wrapper) and a 72 KB body from the retained one (the
same, plus Toucan's `sql`, `args` and `uncompiled` and the `SQLException` chain). Meanwhile nothing
logged the throwable at all: `mw.log/log-api-call` wraps only `respond` and sits *outside*
`catch-api-exceptions`, so by the time it runs the throwable is already a response map.

The retained middleware is the error path of every endpoint in the product and is deliberately
untouched, so the boundary is scoped to this one route instead.

**What it changes, and only this.** A 5xx entity is replaced; every response the endpoints' contract
defines passes through byte-identical:

| Outcome | What the boundary does |
|---|---|
| A raise or a synchronous throw carrying no `:status-code` | 500 with the generic entity below |
| …carrying `:status-code 500` | the same |
| …carrying a non-500 `:status-code` and no other ex-data | **passed through untouched** — the retained plain-text 400/403/404 |
| …carrying a `:status-code` and a truthy `:errors` | **passed through untouched** — the retained validation envelope |
| …carrying `org.eclipse.jetty.io.EofException` anywhere in its cause chain | **passed through untouched** — a client disconnect, which the retained middleware logs at INFO and answers 204 |
| A response whose `:status` is ≥ 500 | the whole map replaced by the generic entity, keeping that status, so no header computed for the old entity survives |
| Any other response, including `nil` | **passed through untouched** |

The generic entity is exactly:

```json
{"message": "Something went wrong", "error_id": "3f6c1b2e-…"}
```

`"Something went wrong"` is verbatim the text the retained `hide-stacktraces` branch produces, so a
client reading `body.message` reads it unchanged. `error_id` is a fresh UUID per failure and is the
join key to the log.

**What an operator greps for.** One ERROR record per failure, at logger
**`metabase.compat.error-boundary`**, emitted through the host's own SLF4J/Log4j 2 provider (no second
logging binding is introduced). It names the route prefix, the implementation (`clojure` or `kotlin`),
the request method, the URI, the prefix-relative operation, the failure stage (`module-dispatch` for a
raise or throw, `module-response` for a returned 5xx, `module-dispatch-after-response` for a failure
that arrived too late to answer) and the same `error_id` the client was given, and it carries the
original throwable so the stack trace is in the log and nowhere else. Deliberately absent: the query
string, headers, the request body, the session key and any credential.

```bash
# everything the boundary refused to tell a client, for one reported error_id
grep 'metabase.compat.error-boundary' metabase.log | grep 'error_id=<the id from the response>'
```

Two consequences are worth knowing. The sanitized message is not localized — `tru` is a macro Kotlin
cannot invoke, and the one English string is the same one the retained suppressed branch emits. And
because the boundary answers through `respond`, the retained
`analytics/inc! :metabase-api/unhandled-errors` counter no longer fires for this route; the
`middleware.log` request line still reports the 500 exactly as before.

Coverage: `RingEntryPointTest` section 7 (classification, entity, logging, exactly-once, OpenAPI
delegation) and `BookmarkDifferentialResponseTest` Region 16, which drives a real
application-database failure and two differently disclosing injected failures through the full
retained stack on both legs and requires one identical sanitized response and one protected record
each.

### Why a child-first classloader

Spring Framework 7.0.8 compiles against Jakarta Servlet 6.1, while Metabase's Jetty EE9 stack
supplies Servlet 5.0 under the *same* `jakarta.servlet.*` package names — and the EE9 artifact cannot
be dropped, because the websocket server needs it. The bookmarks module is therefore shaded into a
single jar carrying its own Spring, Exposed, Servlet 6.1, Validation and Jackson 3, published with
**no transitive dependencies**, and loaded through this delegation table:

| Delegation | Packages | Why |
| --- | --- | --- |
| **Child-first** | `jakarta.servlet.**`, `jakarta.validation.**`, `org.springframework.**`, `tools.jackson.**`, `org.jetbrains.exposed.**`, `org.hibernate.validator.**` | The module's versions must win. The parent has an incompatible Servlet API and no Spring at all. |
| **Parent-first** | `java.**`, `javax.sql.**`, `clojure.**`, `kotlin.**`, `org.slf4j.**`, `com.fasterxml.jackson.annotation.**`, `metabase.compat.**` | Shared types must be *one* type. `javax.sql.DataSource` crosses the boundary as a value; `metabase.compat.**` is the SPI both sides implement, so it must resolve to the same `Class` on both sides or the classic double-loaded-interface failure follows; `kotlin.**` is one 2.3.20 runtime serving both loaders; `org.slf4j.**` routes the module's logs to Metabase's Log4j 2 instead of a shaded Logback; `jackson-annotations` stays at the host's version (transitively resolved 2.21 — `deps.edn` pins core and databind at 2.21.5, and no 2.21.5 release of annotations exists). |

Two servlet API versions coexist **by loader, never by convergence**. The Tomcat *servlet container*
is excluded, because nothing here binds a port — see [§7](#7-the-seam-and-how-it-is-enforced) for what
that exclusion covers and what it deliberately does not.

The shaded jar is deliberately **not** on the tools.deps classpath — putting it there would place
Servlet 6.1 beside Jetty's 5.0 in the parent, which is the exact collision this design avoids. It is
located instead through `metabase/compat/modules.properties` *inside the compat jar*, one
`<prefix>=<group>:<artifact>:<version>` line per module, resolved against the local Maven repository;
in a release build, from `META-INF/metabase-modules/bookmarks-<version>.jar` inside the uberjar.

### Located is not the same as trusted

Being findable used to be the whole of the contract, and QA finding S7-1 showed what that costs: a
ZIP-valid, CRC-clean jar substituted at the coordinate — or as the embedded resource, or as the nested
jar inside a real release uberjar — was mounted, and `ServiceLoader` ran whatever provider it declared,
at `/bookmark`, under the Metabase service account. Since 2026-08-27 a located artifact is also
*identified* before any of its classes load:

| Recorded by the build, inside the compat jar | Checked at run time, before class loading |
| --- | --- |
| `<prefix>.provider` in `modules.properties`, read from the module's own committed `META-INF/services/metabase.compat.ModuleHandler` | the provider descriptor **inside the artifact** is read as inert zip text and must name exactly that class; `RingEntryPoint` then re-checks the selected instance's class before `init` |
| `<prefix>.sha256` in `module-digests.properties`, over the shaded jar | the SHA-256 of the very copy about to be loaded must equal it |

Both manifests are read from **compat's own code source**, so a copy planted earlier on the classpath
cannot redirect the coordinate. A missing digest or provider entry **fails closed**, and an untrusted
artifact is never retried — only a publication caught in flight is.

What this is not: a signature. It pins the module artifact against *this* compat artifact, so an
attacker who can rewrite the compat jar or the release uberjar rewrites the expectation too;
`bin/build.sh` now writes `<uberjar>.sha256` beside the release artifact for that outer layer, which is
a checksum and not a signature either. And because these jars are not byte-reproducible, the two
publications are one unit: **publish both together** (`./bin/mage backend-publish`), which is what every
diagnostic tells you to do first.

### What the parent classpath actually gains

Two figures, both measured, and they are **not** the same figure. Conflating them is how three
comments in this tree came to claim two, three and two jars respectively while resolution said
something else again.

**(a) The compat publication's own closure — four jars.** This is what the published POM commits to
and what the gate asserts:

| # | Artifact | Why it is there |
| --- | --- | --- |
| 1 | `metabase.backend:clojure-compat` | The publication `deps.edn` names. |
| 2 | `org.jetbrains.kotlin:kotlin-stdlib:2.3.20` | A real runtime dependency of the facade, declared `api` so it reaches the published POM. |
| 3 | `org.jetbrains.kotlin:kotlin-reflect:2.3.20` | Also `api`, and not optional: `kotlin.**` delegates parent-first, so the parent's Kotlin runtime has to be *complete*. With only the stdlib there, `kotlin.jvm.internal.Reflection` decides once that reflection is unavailable while `kotlin.reflect.full.KClasses` still resolves out of the shaded jar — Spring's `KotlinDetector` then reports reflection present, takes the Kotlin path, and the module's Boot context cannot refresh. |
| 4 | `org.jetbrains:annotations:13.0` | kotlin-stdlib's own single transitive dependency — `@NotNull`/`@Nullable` for Java consumers, no code. Nothing declares it and nothing can drop it without dropping the stdlib; it is listed because an undisclosed artifact in this closure is what the gate exists to rule out. |

Reproduce it in an **empty** directory, so nothing else can contribute:

```bash
clojure -Sdeps '{:deps {metabase.backend/clojure-compat {:mvn/version "0.0.0-<hash>"}}}' -Spath
```

That set is a **gate, not a claim**: `verifyParentClasspathContribution` (see
[§7](#7-the-seam-and-how-it-is-enforced)) asserts exactly those three external coordinates at exactly
those versions and fails the build on any addition *or* removal. Cross-check with
`./gradlew :clojure-compat:dependencies --configuration runtimeClasspath`.

**(b) What the full Metabase basis actually changes — two additions and one version move.**
tools.deps resolves a version conflict in favour of the newer artifact (`clojure -Stree` marks the
loser `:older-version`), and the Metabase basis already carries Kotlin artifacts of its own, so
adding the coordinate to `deps.edn` does *not* add all four:

| Effect | Artifact | Detail |
| --- | --- | --- |
| **added** | `metabase.backend:clojure-compat` | The facade itself. |
| **added** | `org.jetbrains.kotlin:kotlin-reflect:2.3.20` | Nothing in the basis brought it before. |
| **moved up** | `org.jetbrains.kotlin:kotlin-stdlib` `2.2.0` → `2.3.20` | The 2.2.0 arrives transitively through `opentelemetry-exporter-sender-okhttp` → `okhttp-jvm:5.1.0`, which declares it; `okio-jvm:3.15.0` under it declares an older 2.1.21 again. One Kotlin runtime at the pinned 2.3.20 is what the design requires, so this is the intended outcome rather than a side effect. |
| **unchanged** | `org.jetbrains:annotations` stays at `24.0.1` | The basis already resolves 24.0.1 through `com.vladsch.flexmark`, so compat's transitive 13.0 is superseded and never lands on the classpath. |

Verify with `clojure -Stree` at the repository root, and against the same command with the
`metabase.backend/clojure-compat` line removed from `deps.edn` for a baseline.

**Figure (b) supersedes the AAP's own wording, and a reader holding the AAP should reconcile the two
here.** AAP §0.6.2 states that *"tools.deps therefore adds two jars — `clojure-compat` and
`kotlin-stdlib` — and no more"*, and §0.10.3 that the basis *"gains exactly two jars"*. The **net
count of +2 is right by coincidence; the composition in those two sentences is not.** What resolution
shows is one artifact the AAP does not mention — `kotlin-reflect` — and one it counts as an addition
that was already on the classpath: Metabase's basis carries `kotlin-stdlib` of its own at 2.2.0, so
the coordinate moves that artifact's version rather than introducing it. QA raised the discrepancy as
Issue 5 on 2026-08-28, LOW and non-blocking, against the documentation rather than against the build;
the table above is the accurate record, and nothing in the design changed to produce it.

The difference is harmless in practice, for three reasons that are stated elsewhere in this document
and collected here. `kotlin-reflect` is not optional — figure (a) gives the failure mode in full:
with a parent Kotlin runtime that is missing it, `KotlinDetector` reports reflection present because
`kotlin.reflect.full.KClasses` still resolves out of the shaded jar, and the module's Boot context
cannot refresh. Parent-first `kotlin.**` delegation means the moved stdlib and the shaded one are the
same 2.3.20, so there is one Kotlin runtime across both loaders rather than two. And the move itself
was exercised rather than assumed: on a host resolving the moved 2.3.20, QA's FINAL gate on
2026-08-28 ran the retained bookmarks suites on both legs of the rollback switch (78 assertions each)
and the `modules-config` and `model-boundaries` contract gates — 4,309 assertions, 0 failures.

**One artifact that looks like part of this delta and is not: `jakarta.servlet-api` 6.1.0.** It is on
the parent classpath, and it was there before this pilot. `metabase/saml20-clj:4.2.1`'s own POM
declares `jakarta.servlet:jakarta.servlet-api:6.1.0` as a direct dependency, and `clojure -Stree`
shows it under that top-level entry rather than under `metabase.backend:clojure-compat`, whose closure
is the four artifacts of figure (a) and nothing else. The module's own Servlet 6.1 lives inside its
shaded jar and is reached child-first; the parent's Jetty stack keeps
`jetty-jakarta-servlet-api:5.0.2`, which is unchanged. An audit that finds 6.1.0 on the parent should
attribute it to `saml20-clj`, not to this tree.

Nothing in either figure conflicts with anything Metabase ships, and the Kotlin pair is the same
2.3.20 the module shades, which is why `kotlin.**` delegates parent-first: one Kotlin runtime, two
loaders.

Because `loadClass` delegation alone does not cover resource lookup or the Jakarta Validation provider
lookup — both consult the thread context classloader, and the request thread arrives carrying the
*parent* — the entry point installs the module loader as TCCL around initialization and around every
dispatch, and restores the previous loader in a `finally`.

### Synchronous, same-thread dispatch is mandatory

No executor, async servlet, `CompletableFuture` or thread pool may sit between the Ring handler and
the controller. The permission machinery resolves the acting principal from **thread-local Clojure
dynamic vars** bound per request by the session middleware, and reconstruction from a user id is
provably lossy: refetching a user selects fewer columns than the request-time map carries, dropping
group-manager state and the supplied permissions set. Executing the boundary call on the thread the
middleware already bound is the only arrangement in which the facade and a native Clojure call see the
same principal *by construction*.

Two neutral consequences worth recording: the module adds **no new database pool** — it acquires
connections from the host's existing `ApplicationDB`, which is itself a `DataSource` and takes a
reentrant read lock around every acquisition — and it **binds no port**. No performance benefit is
expected or claimed anywhere in this pilot; the measure of success is that behaviour is
indistinguishable.

---

## 7. The seam, and how it is enforced

`backend/bookmarks` may reference exactly **eight** types from `metabase.compat`, and **no**
`clojure.*` type at all:

`ModuleHandler`, `HostServices`, `HostRequest`, `HostResponse`, `BoundaryFacade`, `TargetKind`,
`AccessResult`, `ContentCheck`.

Everything else in `clojure-compat` — the Ring conversion, the entry point, the scope guard, the
classloader, the `DataSource` — is host infrastructure the module cannot call. Three controls enforce
this, in increasing completeness:

1. **Dependency scope.** `org.clojure:clojure` is absent from the module's compile and runtime
   configurations, so a Clojure type cannot be compiled there at all. Complete for Clojure, and
   deliberately silent about compat. Task: `verifySeamDependencyScope`.
2. **Bytecode reference check — this is the gate.** It reads every class file the module compiles and
   collects the type names its constant pool references, failing the build on any `metabase.compat.*`
   name outside the eight and any `clojure.*` name. Operating on compiled output is what makes it
   complete: it catches an import, a fully-qualified reference, a type used only as a local, and a
   method signature alike — none of which a source-level import rule sees. Note that
   `compileOnly(project(":clojure-compat"))` puts **every** compat class on the compile classpath, so
   the dependency declaration is *not* what enforces the allow-list; this task is. Task:
   `verifySeamBytecode`.
3. **String-literal scan.** The one thing bytecode cannot show: reflective lookup by name. Task:
   `verifySeamStringLiterals`.

All three are wired into `check`, alongside two classpath audits — one per scope of AAP §0.6.2 —
whose reports land under `<module>/build/reports/seam/`:

- **`verifyResolvedClasspathPins`** (Scope A, the module's own `runtimeClasspath`) asserts the pinned
  versions in *resolution* rather than in declaration — the shaded module's POM is intentionally
  empty, so it is not evidence of anything — and that no Clojure, no Tomcat servlet container and no
  Logback artifact resolves, with exactly one Jakarta Servlet API at 6.1.0.

  "No Tomcat" means no Tomcat: the audit forbids the whole `org.apache.tomcat.embed` group as well as
  `org.apache.tomcat:*` and `spring-boot-starter-tomcat`. It was narrower until 2026-08-27, admitting
  `org.apache.tomcat.embed:tomcat-embed-el:11.0.22` on the grounds that only a servlet container can
  register a `ServletWebServerFactory` or bind a listener, and that Hibernate Validator needs Jakarta
  EL to interpolate messages. QA finding S7-2 read the requirement at artifact and class-entry level,
  which is also how AAP §0.10.3 states it — "no Tomcat artifact" — and it was right: 107
  `org.apache.el` classes were being shaded into the child, where `ExpressionFactoryImpl` loaded
  child-first and instantiated.

  The interpolation argument turned out not to hold either. Every constraint in this module declares a
  literal `message`, so no `${…}` expression is ever evaluated, and Hibernate Validator's own
  `ParameterMessageInterpolator` — which needs no EL implementation and ships inside
  `hibernate-validator` — renders them unchanged. `config/WebConfig.kt` therefore declares the
  `defaultValidator` bean itself with that interpolator, Boot's `ValidationAutoConfiguration` backs
  off, and **no EL artifact is substituted**: not Tomcat's, not Expressly, not even `jakarta.el-api`.
  The validation-400 bodies are unchanged, which is asserted rather than asserted-to: the 183-case
  differential suite compares them against the retained leg, and `verifyShadedModuleArtifact` now
  fails the build on any `org/apache/el/`, `jakarta/el/`, `org/apache/tomcat/`, `org/apache/catalina/`,
  `org/apache/coyote/`, `org/apache/jasper/`, `ch/qos/logback/` or `metabase/compat/` class entry in
  the produced jar — a class-entry gate, because the GAV gate alone did not see these.

- **`verifyParentClasspathContribution`** (Scope B, `:clojure-compat`'s `runtimeClasspath`) asserts
  the **exact** dependency closure the compat publication contributes to the retained-Clojure
  classpath — `kotlin-stdlib:2.3.20`, `kotlin-reflect:2.3.20`, `annotations:13.0`, and nothing else,
  four jars counting the publication itself, tabulated as figure (a) in
  [§6](#what-the-parent-classpath-actually-gains). It asserts the closure, not the net change to the
  Metabase basis — figure (b) there — because the closure is what the POM commits to and what a
  regression would widen. Both directions fail: an addition means the closure silently grew, a
  removal means the documented count is stale. The message names the coordinate and the three files
  that state the count.

Detekt's `ForbiddenImport` covers the same rule for **fast in-editor feedback only**. It is not the
gate; skipping it (`-x detekt`) loses no enforcement. The stronger structural option — publishing the
eight SPI types as a separate `clojure-compat-api` artifact so compat internals never reach the
module's compile classpath — was considered and set aside as unnecessary against a bytecode gate that
is complete by construction. It is the escalation if the gate proves porous.

---

## 8. What stays in Clojure, and why nothing was deleted

**`src/metabase/bookmarks/models/bookmark.clj` stays in full.** Six retained production files and six
test files outside the bookmarks tree consume its six `:model/*Bookmark*` registrations — the model
registry, the `:bookmarked` card filter, three search-spec join declarations and the dump/load entity
list. Deleting it would force edits in files this port must not touch.

**`src/metabase/bookmarks/api.clj` also stays, unmodified.** Three concrete payoffs:

- it keeps the clj-kondo module config's `:api #{metabase.bookmarks.api}` accurate, so
  `modules-config-up-to-date-test` still passes;
- it keeps four lint suppressions in place, so the
  `:metabase/validate-defendpoint-has-response-schema` budget stays at **441** rather than dropping to
  437 and tripping the ratchet, which fails on drift in *either* direction;
- it is the live differential-parity baseline, reachable inside a single CI run through the rollback
  switch.

Only the **routing** was replaced, not the file.

### Statements that deliberately stay on Toucan 2

Exposed replaces every statement the **module** issues — the duplicate check, the insert and
read-back, the delete, the ordering replacement and the five-branch list query. Two statements stay on
Toucan by design, because they sit on the retained side of the boundary rather than inside the module:

- the existence lookup `api/read-check` performs, so that `mi/can-read?` has an instance to dispatch
  on;
- `check-allowed-content`'s select of the parent collection's `:type`.

Both are authorization and validation questions the facade answers whole. The claim this pilot makes
is therefore precise: Exposed replaces every statement the *module* issues, **not** every statement the
request path issues.

### Behaviour preserved that a reader may mistake for a bug

- **`DELETE /api/bookmark/{model}/{id}` performs no permission check**, and returns 204 with an empty
  body whether or not a row matched. `GET /api/bookmark` has no per-item check either — it is
  user-scoped SQL. The request that commissioned this port asked for enforcement on create, read and
  delete; the code enforces on create only, and **fidelity wins**. `checkWrite` exists on the facade so
  the interface matches the request, and it is asserted in the parity matrix, but **no endpoint calls
  it**. Adding enforcement would change observable behaviour and break the parity gates; it is a
  follow-on decision outside this pilot.
- **`POST /api/bookmark/{model}/{id}` returns the raw inserted row**, not a normalized result, because
  `frontend/src/metabase/api/bookmark.ts` reads `bookmark.id` off that response to build a cache tag
  and `frontend/` is out of scope.
- **The ordering replacement stays non-atomic** — two separately committed Exposed transactions, so a
  failed insert leaves the delete committed exactly as it does today. An earlier proposal to wrap the
  pair was withdrawn: this is a fidelity pilot, a single transaction would not serialize concurrent
  replacements anyway, and "better" is not the same as "approved". Improving it is a follow-on change
  with its own approval and its own concurrency tests.
- **The module serves five bookmark types** — `card`, `dashboard`, `collection`, `document`,
  `exploration` — over **six** tables (the five bookmark tables plus `bookmark_ordering`). The
  commissioning request named three of each; porting three would reject `document` and `exploration`
  outright.
- **The OAuth scope check is re-applied per matched operation, not per prefix.** `ScopeGuard` matches
  the request's method and relative path against the operations the module publishes and applies
  `ensure-scopes-checked` only on a match, passing anything unmatched straight through. That
  granularity is the whole point: `defendpoint`'s middleware runs *after* an operation has matched, so
  today a scoped token requesting an unknown path under `/api/bookmark` — or a known path with an
  unsupported method — falls through to the router's own 404. A guard wrapped around the whole prefix
  would turn those into a 403, changing observable behaviour for exactly the callers the control exists
  to constrain. See [§11](#11-decisions-that-ship-applied) for why the control has to be re-applied at
  all. The same reasoning applies one level further down, to the route parameters, so the guard's
  grammar carries them: a published segment is a literal, `{name}` for any one non-empty segment, or
  `{name:pattern}` for one segment matching `pattern` whole — anchored, case-sensitive, against the raw
  undecoded segment, compiled once when the operation is parsed. `BookmarksModule` publishes
  `POST /{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}` and its `DELETE`
  twin, so the guard matches no more than the retained route does and a restricted-scope token asking
  for `/bogus/1` or `/card/0` gets the module's decline and the host's 404 rather than a 403. A guard
  that was operation-aware but parameter-blind was the last measured divergence of the pilot, and
  publishing the patterns closed it: [`bookmarks/PARITY.md`](bookmarks/PARITY.md) §10.9 has both
  measured bodies. A malformed specification — an unclosed brace, an empty name, an empty or
  unparseable pattern, a nested brace — fails at parse time naming the specification and the reason,
  because a published operation nobody can parse would either drop the scope check or make a live
  route unreachable.
- **A request the module does not own is *declined*, not answered.** `ModuleHandler.handle` returns a
  **nullable** `HostResponse`, and `null` means "fall through": the module matches method and
  prefix-relative path against its four operations first, and an unmatched path, an unmatched method,
  a `{model}` or `{id}` the retained route regex refuses, `HEAD`, `OPTIONS` and `TRACE` all return
  `null` before the `DispatcherServlet` is consulted. Compat translates that into `(respond nil)`, so
  the host's routing continues past the module to its own terminal
  `{:status 404, :body "API endpoint does not exist."}` — the same answer the retained
  namespace produces, which reaches it the same way (`ns-handler` calls `(respond nil)` on a miss,
  `src/metabase/api/macros.clj:767-777`). Answering inside the module instead would hardcode a body the
  host localizes and, for a known path with an unsupported method, produce a **405 that the retained
  stack produces nowhere** — its dispatch is keyed on the method, so a method miss is simply a miss
  (`src/metabase/api/macros.clj:715-766`) — and it would leave Spring's `TRACE` handler free to echo
  the request, session cookie included, back to the caller. The nullable return is a **recorded
  deviation from AAP §0.4.5**, whose SPI sketch returns a non-null `HostResponse`; it is required by
  §0.2.4's "the wire format and its security controls are frozen", and the ownership test is
  implemented in the module rather than borrowed from `ScopeGuard` because the guard's operation type
  is a compat internal and not one of the eight SPI types a ported module may name (§0.2.4).
- **Route parameters are part of ownership, not just of validation.** `defendpoint` infers a clout
  route regex from the same route-params schema (`src/metabase/api/macros.clj:179-205` via
  `src/metabase/api/common/internal.clj:34-64`) and compiles the route with it, so on the retained side
  a `{model}` outside the five kinds or an `{id}` that is not `[1-9]\d*` matches **no route** and the
  Malli refusal at `src/metabase/bookmarks/api.clj:50-52` is unreachable from the wire.
  `BookmarksModule` holds both parameters to the same patterns — `{model}` derived from `TargetKind`'s
  members rather than restated, `{id}` matched whole-segment against the raw path — and declines what
  the retained route declines. It publishes those patterns on the operations that carry them, and
  compiles its own ownership matcher **from the same strings**, so the module's matcher and
  `ScopeGuard`'s cannot drift apart: one edit to `OPERATIONS` moves both.
  `BookmarkController`'s own `{model}`/`{id}` validation stays: it is what
  an id the pattern *admits* and no `Long` can hold still receives, identically on both legs, and it is
  the port of a retained schema that is equally unreachable through the router. See
  [`bookmarks/PARITY.md`](bookmarks/PARITY.md) §10.8 for the measurement of every case on both sides.
- **A fractional `item_id` is rejected, not rounded.** The module's Jackson mapper disables
  `DeserializationFeature.ACCEPT_FLOAT_AS_INT`, so `{"orderings": [{"type": "card", "item_id": 1.5}]}`
  answers **400** rather than silently coercing to `1` and persisting it — matching retained
  `ms/PositiveInt`, which rejects a fractional number outright. Nothing else about number binding is
  changed.

---

## 9. Scaffolding reuse

This tree is retained as scaffolding for later ported modules **conditional on the gates in
[§12](#12-gates-and-thresholds) passing**. The claim is deliberately narrow.

**Reusable unchanged:** the build (shared conventions in `settings.gradle.kts`, `build.gradle.kts` and
`gradle/libs.versions.toml`), the child-first classloader, the Ring entry point, the scope guard, the
Ring/`HostRequest` conversion, and the facade's identity operation. A second module is one
`include(...)` line in `settings.gradle.kts` plus one line in `modules.properties`.

**What a second module still has to add:** `TargetKind` and `AccessResult` are *bookmarks'*
authorization vocabulary, not a general one. A module with different permission targets adds its own
enum and the matching `checkRead`/`checkWrite` overload — small and additive, but a real
`clojure-compat` change. **This pilot does not claim a later module plugs in with no compat edit.**

One structural guarantee matters for reuse: `ModuleClassLoader` builds **one child loader per
artifact**, never a shared loader over several jars. A shared loader would merge two modules' private
Spring graphs and let one module's Jackson or Exposed version decide the other's behaviour.
`RingEntryPoint.ringHandler(prefix)` selects by `routePrefix`, so modules coexist without ambiguity —
and that is proven with two *artifacts*, not two classes: the packaging test builds a second synthetic
shaded provider jar and asserts that each prefix resolves to its own provider and that neither loader
can see the other's classes.

---

## 10. Disposal

A pilot whose failure mode is an un-revertable public API surface is not a pilot. The complete path is
nine steps:

| # | Step | |
| --- | --- | --- |
| 1 | Delete the `backend/` tree | |
| 2 | Revert the `"/bookmark"` value in [`src/metabase/api_routes/routes.clj`](../src/metabase/api_routes/routes.clj) to `(+auth 'metabase.bookmarks.api)`, and drop the `(:import (metabase.compat RingEntryPoint))` form | **load-bearing** |
| 3 | Remove the `metabase.backend/clojure-compat` coordinate from `:deps` in [`deps.edn`](../deps.edn), and the `:mvn/repos` note that explains why it needs no repository entry | **load-bearing** |
| 4 | Remove the `backend-publish` task from [`bb.edn`](../bb.edn) | |
| 5 | Remove the publish step and the JDK pin from `.github/actions/prepare-backend/action.yml` | |
| 6 | Remove the publish, jar-embedding and licence-append steps from `bin/build.sh` | |
| 7 | Remove the Gradle verification job and the differential leg from `.github/workflows/backend.yml` | |
| 8 | Remove `backend/**` from `backend_sources` and the `openapi` filter in `.github/file-paths.yaml` | |
| 9 | Remove the `backend/` entries from [`.gitignore`](../.gitignore), including the wrapper-jar negation | |

`resources/openapi/openapi.json` and `.clj-kondo/config/modules/config.edn` are **regenerated rather
than reverted** — they are generated artifacts, so the generator's output is authoritative.

**Reverting only steps 2 and 3 restores the public API surface immediately**; the remaining seven are
cleanup and can follow at leisure. Step 2 puts the retained Clojure handlers back on the route and
step 3 removes the classpath dependency; together they are the whole of the runtime change.

---

## 11. Decisions that ship applied

`review_rules` reports **no user rules** for this project. Nothing in this document derives from a
project rule, and none is invented here: the binding constraints are the commissioning request's own
MUST/MUST-NOT list and the gates in [§12](#12-gates-and-thresholds). A reader who assumes a rules
document exists will look for constraints that are not there.

### The non-negotiable boundary

This pilot **must not**: modify `permissions`, `session`, `users`, the `app-db` core, the query
processor, the driver system, or any content-type module other than `bookmarks`; modify `frontend/`;
modify or replace any JDBC driver jar; alter the application-database schema or migration history; or
break the public REST/OpenAPI contract for `/api/bookmark`.

It **must preserve exactly**: the bookmark query output per bookmark type; permission enforcement on
bookmark create, read and delete as the code actually performs it (see
[§8](#8-what-stays-in-clojure-and-why-nothing-was-deleted)); and every endpoint outside
`/api/bookmark`, unchanged.

The Kotlin module **must not** call the retained identity and authorization modules directly. Every
such call goes through the single `BoundaryFacade` in `clojure-compat`, and the facade's behaviour must
be verified identical to native Clojure calls for the same inputs before the pilot is considered
complete — the allow/deny parity matrix in [§12](#12-gates-and-thresholds).

One MUST-NOT the commissioning request could not have anticipated, because it is invisible until you
replace the router: **`defendpoint` automatically applies an OAuth scope check** to any endpoint that
declares no `:scope`, and all four bookmarks endpoints rely on that default. `+auth` alone does **not**
supply it, so a raw Spring handler mounted behind `+auth` would silently *lose* a security control.
`ScopeGuard` re-applies it **per matched operation** — and, where the retained route constrains a route
parameter, per matched *parameter* — never per prefix; see
[§8](#8-what-stays-in-clojure-and-why-nothing-was-deleted) for why the granularity matters.

Two boundary facts follow structurally rather than by discipline: the Exposed `Table` objects **mirror**
the Liquibase-managed schema and never author it — nothing in the runtime can generate DDL, because
the auto-configuration that would is excluded and no DDL-generating dependency is declared — and no
JDBC driver or connection pool is declared anywhere in this tree, since the module receives a
`DataSource` from the host.

### Three judgements that are properly the user's

Each ships with the plan's default applied and called out in the pull request, so a reviewer sees the
reading rather than inferring it.

| Conflict | Default applied | Why |
| --- | --- | --- |
| **C-3** — the "0 modifications outside `src/metabase/bookmarks/` and the new facade" gate | Read as **zero modifications to retained Clojure *behaviour*** outside those paths, measured against a ten-file allow-list, and reported as a **relaxation** rather than as the verbatim gate passing | The request itself mandates a new Kotlin tree, a Gradle build, CI green and a Spring-served route prefix — none achievable without touching files outside those paths. A contrary instruction would mean abandoning either the Gradle build or the CI-green requirement. |
| **C-8** — a third boundary operation, against "exposing exactly" two | **Expose `checkAllowedContent`** | `check-allowed-content` runs on collection-bookmark create and surfaces a 400 *with a message*, so it cannot be folded into a Boolean permission result. Omitting it would silently drop an enterprise validation the current code enforces. |
| **C-10** — the runtime accepts five `model` values, the committed OpenAPI artifact exposed four | **The Clojure source is the behavioural authority**: regeneration adds `"exploration"`, and the diff ships as a deliberate contract correction, **not** counted as a parity pass. The committed artifact now carries the five-member enums, and the three `/api/bookmark` path objects regenerate byte-identically ([§15](#15-verification-status-of-the-commands-in-this-document)) | The alternative is hand-editing a generated file so it disagrees with the code it describes. |

Two further decisions are recorded rather than left to be inferred. The **registry** requirement is
read as governing the module's compile and runtime dependency graph, which is Maven Central only; the
build tool itself comes from its vendor's distribution service through the committed, checksum-pinned
wrapper, because no Gradle distribution has ever been published to Maven Central. And **"preserve SQL
output exactly"** is read as semantic identity — identical rows, columns, order and parameter binding
on each supported application database — because two independent generators will never emit
byte-identical text, and a gate on text would fail on whitespace before it tested behaviour. Both SQL
strings are captured for human review; the assertion is on results.

---

## 12. Gates and thresholds

| Gate | Threshold as commissioned | What is actually measured |
| --- | --- | --- |
| **REST API parity** | 100% of `/api/bookmark` endpoints, identical schema | **Behaviour:** measured by `BookmarkDifferentialResponseTest` — **183 cases** over two identically composed host stacks; see the note below and [`bookmarks/PARITY.md`](bookmarks/PARITY.md) §9.3 for the instrument, §9.2 for the three comparison treatments. **Schema:** the three paths and four operationIds are preserved; the `"exploration"` addition ships as the C-10 correction and is **not** counted as a parity pass. **No behavioural divergence is open.** The one that was — an invalid `/{model}/{id}` answered 400 where the retained router declines and the host answers 404 — is closed in `BookmarksModule`, whose ownership test now holds `{model}` and `{id}` to the route regexes `defendpoint` infers from the same schema; PARITY.md §10.8 records the measurement on both legs, including the two ids the pattern deliberately admits. The last residual of the same defect — a token carrying restricted scopes refused for scope by compat's `ScopeGuard` where the retained router matches nothing and answers 404 — is closed too: the guard's grammar now carries the route-parameter patterns the module publishes, so both legs answer the host's 404. PARITY.md §10.9 records the before-and-after bodies and the two perturbations that show the assertions are not vacuous. Two further divergences were found by QA on 2026-08-28 and are closed rather than accepted: a `PUT /ordering` body whose top level is not a JSON object answered a *missing-key* envelope where the retained schema refuses the document whole (`{"specific-errors":["invalid type, received: …"],"errors":{}}`), which `BookmarkExceptionHandler` now reproduces including Clojure's own reading of a `false` body as falsey — PARITY.md §10.15; and the four bodies of that family whose top level is a JSON *string*, whose cause was one layer further out, in compat's Ring conversion forwarding a decoded string's raw characters instead of re-encoding them — PARITY.md §10.16. **Nothing in §10 is open.** Six deviations remain and every one is measured and accepted: five on the wire — §10.2 four English strings where the retained stack localizes, §10.11 a form-encoded body, §10.12 the lost duplicate-create race, §10.14 a non-finite numeric value, §10.17 an ordering list beyond the driver's parameter ceiling, where the retained leg answers 500 and this implementation answers 204 — and one not on the wire, §10.7. |
| **Interop Boundary fidelity** | Identical allow/deny to native Clojure calls, 0 discrepancies | **342 cases**, each asserting the exact three-valued result (`NotFound` / `Denied` / `Allowed`) or the exact `Rejected` text — 300 permission cases across five targets, five principals and six states, 30 API-key read cases, and 12 content-validation cases — plus `currentUserId()` on and off the bound thread. Zero tolerance. Principals are established by composing the real session middleware around the comparison, never reconstructed from a user id. |
| **Test suite** | 100% of the module's assertions ported, CI green | All **36** assertions accounted for at assertion level in [`bookmarks/PARITY.md`](bookmarks/PARITY.md) — 31 in the controller test, 3 cross-endpoint, 2 model-level — every one executable rather than merely mapped. Both Gradle test tasks green on all three engines. Both Clojure test files pass unmodified in both legs of the differential run. The contract tests still pass: `modules-config-up-to-date-test`, `model-boundaries-test`, and the kondo ratchet with the budget still at **441**. |
| **No collateral change** | 0 modifications outside `src/metabase/bookmarks/` and the new facade | Per C-3: `git diff --name-status` against the merge base lists only paths under `backend/` and the **ten** allow-listed files — `routes.clj`, `deps.edn`, `bb.edn`, `prepare-backend/action.yml`, `bin/build.sh`, `backend.yml`, `file-paths.yaml`, `openapi.json`, `.gitignore`, `.clj-kondo/config/modules/config.edn`. **An eleventh path is a failure.** Reported as a relaxation; the verbatim gate is not reported as passed. |

### The REST-parity instrument, in one paragraph

`module-verification/src/test/kotlin/metabase/verification/BookmarkDifferentialResponseTest.kt` builds
**two** Ring stacks the way `test/metabase/server/test_handler.clj:9-13` builds one — `make-handler`
over `make-routes` over a one-entry route map — so both legs carry the host's whole middleware onion in
production order: session resolution and `bind-current-user`, `+auth`, `wrap-json-body` and
`wrap-streamed-json-response`, `catch-api-exceptions` and `catch-uncaught-exceptions`, the security
headers, the fallback content type. The **only** difference is the leaf:
`(api.macros/ns-handler 'metabase.bookmarks.api)` on one side — what `routes.clj:187` mounts under the
rollback switch — and `RingEntryPoint.ringHandler("/bookmark")` on the other, which is `:188`. A
transparent probe inside `+auth` records whether the leaf answered, **declined**, or was never reached,
which is what the unauthenticated and fall-through cases assert. `wrap-json-body` is the reason the
harness exists: in production it installs a decoded map as `:body`, and every earlier Kotlin test
hand-composed a `ByteArrayInputStream` instead — a shape the host never produces — so `PUT /ordering`
had never been exercised as it is actually called. The comparison treatments, the per-group case
counts and the per-case list are in PARITY.md §9.2 and §9.3.

### Coverage is not instrumented, and cases are counted instead

**No coverage instrumentation is configured in this build, and that is deliberate.** No module applies
JaCoCo or Kover, no task computes a coverage figure, and nothing in `check` asserts one — which is one
command to confirm, over the only files that could configure it:

```bash
grep -rniE "jacoco|kover" --include='*.gradle.kts' --include='*.versions.toml' \
  --include='gradle.properties' backend       # no match, exit status 1
```

The reason is not oversight. AAP §0.6.1 pins the dependency inventory for this pilot and names no
coverage plugin in it, and the AAP sets no coverage threshold anywhere — so there is no number to
measure against, and adding a plugin the pinned plan does not name would widen that inventory in order
to close a documentation gap. QA raised the absence as Issue 4 on 2026-08-28, LOW and explicitly
non-blocking for the same reason; this subsection is the record it asked for.

What exists instead is a case count, which is a different measurement. The three modules' test tasks
hold **13** test classes — five in `:bookmarks:test`, three in `:clojure-compat:test`, five in
`:module-verification:test` — and each writes a JUnit report per class under
`<module>/build/test-results/test/`. The sizes those reports name:

| Task | Cases | Per class |
| --- | --- | --- |
| `:bookmarks:test` | 354 | `BookmarkControllerTest` 134, `BookmarkServiceTest` 106, `BookmarkResultNormalizerTest` 62, `DialectTest` 38, `db/BookmarkOrderingRepositoryTest` 14 |
| `:clojure-compat:test` | 569 | `BoundaryFacadeParityTest` 348 — the 342-case facade matrix of the table above (`checkRead` 180, `checkWrite` 150, `checkAllowedContent` 12), plus `currentUserId()` on and off the bound thread, three audit-event cases and one case that checks the matrix's own arithmetic; `RingEntryPointTest` 141; `ModuleClassLoaderTest` 80 |
| `:module-verification:test` | 269 | `BookmarkDifferentialResponseTest` 183, `ModulePackagingTest` 46, `BookmarksUnionQueryTest` 19, `BookmarkConcurrentCreateTest` 18, `BookmarkCrossEndpointTest` 3 |

Those are the figures of one unfiltered `./gradlew check` on H2 measured on 2026-08-28 after the QA
FINAL gate's findings were resolved: **1,192** cases across the 13 classes, 0 failures, 0 errors, 0
skips. QA's own FINAL-gate run of the same three tasks counted **1,133** four times over — H2 twice,
PostgreSQL and MySQL, each with 0 failures, errors or skips — and the 59-case difference is entirely
new coverage added while closing that gate: 17 in `RingEntryPointTest` for the seam's media-type
discrimination (PARITY.md §10.16), 20 in `ModuleClassLoaderTest` for the stale private-copy sweep, 20
in the differential harness and 2 in `BookmarkControllerTest` for the root-refusal envelope
(§10.15). A figure in this table is therefore a measurement with a date, not a property of the tree.

Two of those figures say more than their size. Every assertion in `BookmarkControllerTest` reaches the
controller through the production dispatch route — a real `HostRequest`, the production
`HostServletRequest`, the real `DispatcherServlet` of a real Boot context, the production
`HostServletResponse` — with no mock dispatch, no direct controller call and no hand-built exception
resolver anywhere in the file, which is what AAP §0.4.4 requires and why all four error paths the
module answers (the validation 400, the duplicate 400, the 403 and the 404) are exercised where a
silently unregistered exception resolver would show. And the differential harness compares whole
responses against the retained leg rather than against an expectation this tree wrote.

**None of that is a branch-coverage figure, and it should not be read as one.** Branch coverage here is
*unmeasured*, not measured and found adequate: nothing in this build can say which branches of
`web/BookmarkExceptionHandler.kt`, `db/Dialect.kt` or `db/BookmarksUnionQuery.kt` a run reached, or
name one it never did. A contributor who wants that figure should add **Kover**, the Kotlin-native
choice, to `build.gradle.kts`'s shared conventions — and should treat it as what it is: a build change
that extends the AAP's pinned dependency inventory, and needs the same approval as any other addition
to it.

---

## 13. Layout

```text
backend/
├── settings.gradle.kts          rootProject metabase-backend; the three include(...) lines
├── build.gradle.kts             shared conventions, the version scheme, the seam checks
├── gradle.properties            JVM args; toolchain auto-download disabled
├── gradle/libs.versions.toml    every pinned version, stated once
├── gradle/wrapper/              the 9.5.1 distribution URL and its SHA-256, plus the committed jar
├── gradlew, gradlew.bat         Gradle 9.5.1 wrapper
├── README.md                    this file
├── clojure-compat/              20 files. Parent classpath. Clojure (compileOnly) + kotlin-stdlib
│                                and kotlin-reflect only. The facade, the entry point, the scope
│                                guard, the Ring conversion, the classloader, the app-db DataSource.
├── bookmarks/                   33 files. Shaded and child-loaded. Spring Boot, Exposed, Servlet 6.1
│                                and Jackson 3 live inside its jar; org.clojure:clojure does not.
└── module-verification/         5 files. Tests the SHADED artifact through the composed stack, and
                                 must never see the bookmarks main output. The fifth is the
                                 differential full-response harness of §0.10.2, a path the AAP's
                                 66-file enumeration does not name — see §12.
```

---

## 14. Troubleshooting

**`ClassNotFoundException: metabase.compat.RingEntryPoint`**
You did not publish. Run `./bin/mage backend-publish`. The class is named in an `(:import …)` form in
`routes.clj`, so it must resolve even when the rollback property selects the Clojure implementation.

**`The retained-Clojure classpath resolved to zero entries`**
There is **no preparatory task to run by hand**: `cd backend && ./gradlew check`,
`:module-verification:test` and `:module-verification:verifyTestRuntimeClasspath` all schedule the root
`extractClojureClasspath` (and `extractClojureJvmOpts`) themselves, on a cold tree and on a cold project
cache. `verifyRetainedClojureWiring` fails the build if that wiring is ever lost again, and the CI job
carries a `--dry-run` cold-graph step against the same regression.

So if you see this message, the extraction ran and produced an **empty** file. Look at
`build/clojure-classpath.txt` and at what `clojure -A:dev:test:ee:ee-dev -Spath` prints from the
repository root; the usual cause is an unpublished or stale `metabase.backend/clojure-compat`
coordinate in `deps.edn`, which makes every `clojure` invocation fail (see the next entry).

The message is a task-**execution** failure, from `:module-verification:verifyTestRuntimeClasspath` or
from `:module-verification:test`. If you instead see it prefixed by `Could not determine the
dependencies of task ':module-verification:test'`, the build script is older than this document: that
form was a defect in which reading the classpath handle through a plain `provider { }` dropped the
handle's `builtBy`, so nothing scheduled the extraction and the build could not start. Producing the
file explicitly (`./gradlew extractClojureClasspath`) will unblock you in the meantime, but the wiring
regression is what should be reported.

**A `deps.edn` coordinate mismatch, or a CI hash-check failure**
A `backend/` source changed, so the content hash moved. Re-publish and commit the rewritten
coordinate in the same commit as the source that moved it:

```bash
cd backend && ./gradlew -q printBackendVersion   # copy this into the deps.edn :deps entry
```

**404 on every `/api/bookmark` route**
The router dispatches on the first path segment and **rewrites `:path-info` to the remainder** before
calling the handler, so the Spring handler mappings must be written against the *relative* form —
`"/"`, `"/card/42"`, `"/ordering"` — not the absolute `/api/bookmark/...` path.

**`jakarta.validation` provider not found, or `application.properties` not found**
The thread context classloader was not switched to the module loader. `loadClass` delegation does not
cover resource lookup or the validation provider lookup; both consult the TCCL, and the request thread
arrives carrying the parent loader.

**`./gradlew` fails on a missing `gradle-wrapper.jar`**
`*.jar` is ignored repository-wide, so the committed wrapper jar depends on the
`!backend/gradle/wrapper/gradle-wrapper.jar` negation in [`.gitignore`](../.gitignore). If the jar is
absent from your checkout, that negation was dropped.

**`:bookmarks:detekt` fails with `IllegalArgumentException: 25.0.3`**
Detekt 1.23.8 cannot run on a JDK 25 daemon. See [§2](#2-build-and-publish) for the JDK-21-daemon form
and the `-x detekt` alternative.

**A test command appears to succeed instantly against PostgreSQL or MySQL**
The connection URI was probably unquoted, so the shell split it at `&` and backgrounded the command.
Quote it.

**Every HTML route returns HTTP 500 `Failed to load template 'frontend_client/index.html'. Did you
remember to build the Metabase frontend?`, while `/api/health` returns 200**
The frontend was never built in this checkout. Neither symptom has anything to do with the bookmarks
port: the message comes from `metabase.server.routes.index/load-template`, the missing resource is generated
output that [`.gitignore`](../.gitignore) excludes, and `/api/bookmark` is unaffected — the split
between a failing page and a healthy API is the signature of this and not of a route or classloader
problem. Build the frontend as [§1](#1-prerequisites) sets out; the running instance serves the
entrypoint on the next request, so no restart is needed.

---

## 15. Verification status of the commands in this document

Every Gradle and publish command above was run in a Linux development container against this
checkout — `build`, `check`, `build -x detekt`, the JDK-21-daemon form, `publishToMavenLocal`,
`--offline`, the `GRADLE_OPTS=-Dmaven.repo.local=…` form, both `./bin/mage backend-publish` and
`bb backend-publish`, both `print…` tasks, both `extract…` tasks, `:bookmarks:test`,
`:module-verification:test`, `:bookmarks:dependencies`, `:clojure-compat:dependencies`,
`:clojure-compat:verifyParentClasspathContribution` — including a deliberate perturbation of its
expected set, to see both the *unexpected artifact* and the *no longer resolves* failures fire — and
`check` with the engine properties set. The output was confirmed to be JVM 25 bytecode (class-file
major version 69) even when the daemon runs on JDK 21.

The read-only measurements the classpath-delta and coverage subsections rest on were run here as well.
`clojure -Stree` at the repository root is where every row of figure (b) in
[§6](#what-the-parent-classpath-actually-gains) comes from, including the `saml20-clj` attribution of
`jakarta.servlet-api` 6.1.0 — cross-checked against `metabase/saml20-clj:4.2.1`'s own POM in the local
Maven repository, because an isolated `-Sdeps` resolution of that coordinate alone reaches for the
OpenSAML artifacts that `deps.edn`'s `"opensaml"` repository serves and fails without network access.
The coverage grep of
[§12](#12-gates-and-thresholds) was run and exits 1 with no match. The per-class case counts in that
same subsection were read from the JUnit reports each test task writes under
`<module>/build/test-results/test/` rather than counted from source, and the run they came from was
filtered to one class in `:module-verification`, which is why that row says so and why the four
remaining figures there are attributed to QA's run instead.

The custom-local-repository form of [§2](#publishing-somewhere-other-than-m2repository) was measured
rather than reasoned, because an earlier revision of this section stated a mechanism that does not
work. All three levers were exercised against a repository outside `~/.m2`, using a probe coordinate
published *only* there so the default repository could not rescue the experiment: the `GRADLE_OPTS`
publish landed both artifacts in it; `-Sdeps '{:mvn/local-repo …}'` and a `$CLJ_CONFIG/deps.edn`
carrying the same key each returned a `-Spath` rooted entirely in it, while the identical command
without them failed with `Could not find artifact … in central`; `-J-Dmaven.repo.local` alone failed
the same way, which is the claim that has been removed; and
`ModuleClassLoader.locateModuleArtifact("/bookmark")` under `-Dmaven.repo.local` returned the shaded
jar's `file:` URL from that repository, and under an empty one threw
`ModuleArtifactNotFoundException` naming both search locations. The isolated-`HOME` alternative was
tested and does **not** work: with `HOME` overridden the JVM still reported the account's real
`user.home`, and resolution still came out of the real `~/.m2/repository`.

The workflow changes in [`.github/workflows/backend.yml`](../.github/workflows/backend.yml) were
validated statically, which is all a workflow file admits outside GitHub's runners: `actionlint`
1.7.7, with and without `-shellcheck`, reports no diagnostic, and the argument vector each
differential leg builds was simulated per engine to confirm the MySQL URI's `&` arrives as one
argument rather than backgrounding the command. The later *cold-graph guard* step is the one workflow
command that was also run verbatim on this host: `rm -f build/clojure-classpath.txt
build/clojure-jvm-opts.txt && ./gradlew --no-daemon --dry-run check` resolves the graph and schedules
both extraction tasks, and the same command against the pre-fix build scripts fails, so the guard is
known to bite rather than assumed to. `actionlint` 1.7.12 reports no diagnostic on the edited file.

These are the exceptions, stated rather than implied:

- **`gradlew.bat`** — committed for Windows parity and **not exercised here**; this host is Linux.
- **`./bin/mage start-db postgres|mysql latest`** — **not run**, for the reason
  [§4](#why-not-binmage-start-db) now gives: it `docker kill`s and `docker rm`s a fixed container name
  before starting, and the containers on the verification host are shared with other work. What was
  run instead is the recipe §4 actually documents. Both `docker run` forms were executed verbatim
  under a private container name on a private host port and then `docker stop`ped, and each was
  confirmed to accept a connection **through the documented URI**, using the JDBC drivers this
  repository already resolves: `postgres:14-alpine` answered as PostgreSQL 14.24 over
  `jdbc:postgresql://localhost:<port>/mb_test?user=mb_test` (PostgreSQL JDBC 42.7.12), and `mysql:8.0`
  answered as MySQL 8.0.46 over `jdbc:mysql://localhost:<port>/mb_test?user=root&password=` (MariaDB
  Connector/J 2.7.10, which is what serves a `jdbc:mysql:` URI here). Both containers were removed
  afterwards and no shared container was touched. `./gradlew check` with the two engine properties
  pointed at *those* containers was not re-run for this revision, so the server legs of
  `be-gradle-check` and `be-bookmarks-differential` remain verified as workflow definitions and as the
  argument vector each leg builds, executed on GitHub's runners against the service containers those
  jobs declare.
- **`clojure -M:run` and `bin/test-agent`** — no server was booted and the Clojure suite was not run
  for this document. What was verified is the part that concerns this tree: that a Clojure invocation
  resolves the published facade from the local Maven repository, and that the route value under each
  setting of the rollback property selects the intended implementation and reports the expected three
  paths and four operationIds.
- **`bin/build.sh`** and the `META-INF/metabase-modules/` uberjar embedding — the release path is
  described from the design; a full release build was **not** run for this document.
- **`bun run generate-openapi`** — run, and the diff **measured** rather than described, because the
  committed artifact is stale for reasons that have nothing to do with this tree. Regeneration in this
  checkout produces **586** path objects against the committed **516**: **78 added, 8 removed and 149
  modified** — 235 path objects in all, and **every one of them is a non-bookmark path**. All three
  `/api/bookmark` path objects regenerate **byte-identically** to what is committed, the
  five-member `model` enum and the `orderings[].type` enum included, so the C-10 correction is already
  in the committed file and no further bookmark change is pending.

  The staleness is upstream and pre-existing: `.github/workflows/lint.yml` generates the spec and lints
  it, but never diffs it against the committed copy, so drift accumulates without CI noticing. This
  change set deliberately does **not** rewrite 235 other endpoints' documented contract to fix that —
  it is not this pilot's artifact to move, and doing it here would bury the bookmark change in an
  unreviewable diff. What this pilot does own is asserted instead: a step in
  [`.github/workflows/backend.yml`](../.github/workflows/backend.yml) regenerates the spec and requires
  the three `/api/bookmark` path objects to come back identical, so a change to the Kotlin route surface
  that silently altered the published contract fails the build even while the rest of the artifact
  stays as it is. Regeneration writes `resources/openapi/openapi.json` in place, so run it on a clean
  working tree and expect those 235 unrelated path objects to appear in `git diff`; discard them unless
  updating that artifact is the point of your change.
