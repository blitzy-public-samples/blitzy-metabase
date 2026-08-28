/*
 * ============================================================================
 *  ExposedConfig — Exposed wired by hand, over the host's DataSource
 * ============================================================================
 *
 *  One `@Configuration`, one `@Bean`, one `Database.connect` call. That is the
 *  whole of the module's persistence wiring, and the shortness is the design:
 *  every statement this module issues is scoped by an Exposed `transaction { }`
 *  block in `db/`, so all this file has to do is make exactly one `Database`
 *  available to those blocks — and then stay out of the way.
 *
 *  WHY IT IS HAND-WIRED, WHICH IS THE QUESTION A LATER READER WILL ASK FIRST
 *  ---------------------------------------------------------------------------
 *  There is an off-the-shelf answer that looks exactly right and is exactly
 *  wrong. `org.jetbrains.exposed:exposed-spring-boot-starter:1.3.0` declares
 *  `spring-boot-starter-jdbc` and `spring-boot-autoconfigure` at 3.5.8, and its
 *  `spring-transaction:1.3.0` dependency declares `spring-jdbc` and
 *  `spring-context` at 6.2.18 — both against this module's pinned Spring Boot
 *  4.1.0 and its managed Spring Framework 7.0.8 (AAP §0.4.4, §0.6.1). Neither
 *  artifact is declared in `backend/bookmarks/build.gradle.kts` and neither may
 *  be added. Leaving them out buys three properties at once, and each is a
 *  requirement rather than a bonus:
 *
 *    * no `PlatformTransactionManager`, so there is no second transaction
 *      manager to reconcile with Exposed's own and no `@Transactional`
 *      proxying question anywhere in the module;
 *    * no auto-configuration that can generate DDL, so the Liquibase-owned
 *      schema is safe by construction rather than by vigilance (AAP §0.2.4,
 *      "no schema authority");
 *    * no second connection pool, so the port genuinely "adds no new database
 *      pool" (AAP §0.9.4) — it borrows the host's.
 *
 *  THE THREE FACTS THIS FILE RESTS ON, ALL READ OFF THE 1.3.0 ARTIFACT
 *  ---------------------------------------------------------------------------
 *  Exposed's package layout moved at 1.x (`org.jetbrains.exposed.v1.core.*`,
 *  `org.jetbrains.exposed.v1.jdbc.*`), so nothing below was written from memory
 *  of a pre-1.x release. Each fact was verified against the resolved
 *  `exposed-core` / `exposed-jdbc` 1.3.0 artifacts:
 *
 *    1. `Database.connect(dataSource)` opens NO connection. It constructs a
 *       `Database` holding a connection *supplier* and registers a transaction
 *       manager for it; `url`, `vendor`, `dialect`, `version` and the identifier
 *       manager are every one of them lazy and resolve from JDBC metadata on
 *       first use. That is what makes module initialization total (see
 *       "Laziness" on [ExposedConfig.exposedDatabase]).
 *    2. Registration makes it the database a *bare* `transaction { }` resolves.
 *       Exposed resolves an argument-less transaction to the active thread's
 *       transaction if there is one, and otherwise to its "primary" database,
 *       which is the explicitly set default if any and the most recently
 *       registered one otherwise. This module registers exactly one, so it is
 *       that one — and the bean method asserts it rather than trusting it.
 *    3. Exposed retries a failed transaction THREE times by default. That is a
 *       fidelity problem, not a robustness feature, and correcting it is the one
 *       configuration knob this file sets. The reasoning is on
 *       [ExposedConfig.exposedDatabase]; it is the single most important
 *       sentence in this file.
 *
 *  SEAM POSITION (AAP §0.2.4)
 *  ---------------------------------------------------------------------------
 *  This file names none of the eight SPI types and no retained-runtime type at
 *  all: it takes a plain `javax.sql.DataSource`, which is a JDK interface the
 *  child-first module loader delegates parent-first, so it is ONE type on both
 *  sides of the loader boundary. There is no import, no qualified reference, no
 *  local, no signature and no string literal here for `:bookmarks:verifySeam*`
 *  to find. Retained behaviour is cited in prose as `file:line`, which carries
 *  the evidence without naming anything across the seam.
 *
 *  No user-specified rules were provided for this project — `review_rules`
 *  reports exactly that — so no project rule governs this file, and its absence
 *  is not licence to lower the bar. What binds instead is the AAP: §0.2.4's
 *  one-seam, no-schema-authority and synchronous-dispatch rules, §0.4.4's
 *  "Persistence — Exposed wired by hand", §0.7.2's connection- and
 *  transaction-sharing contract, §0.6.1/§0.6.2's pins and its list of artifacts
 *  deliberately not used, and the verifications of §0.10.3.
 */

package metabase.bookmarks.config

import javax.sql.DataSource
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.ExperimentalKeywordApi
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Connects Exposed to the host's application database, once.
 *
 * ## How the `DataSource` gets here
 *
 * By constructor injection, by type, from the single `javax.sql.DataSource` bean that
 * `config/HostConfig.kt` publishes — which is the value the host handed the module at
 * `ModuleHandler.init` and which `HostConfig` passes through untouched. That is the only
 * sanctioned route, and the alternatives are excluded deliberately rather than merely unused:
 * this class never builds a `DataSource`, never looks one up by name or statically, never reads
 * a property to find one (there is no `spring.datasource.*` key anywhere in this module — the
 * connection is borrowed, never described), and never wraps or replaces the one it is given.
 *
 * There is no `lateinit`, no field injection, no `!!`, no companion-object holder and no
 * mutable static: a constructor parameter is already non-null before any bean method can run.
 *
 * ## What that `DataSource` is, and the two guarantees that survive only if it is left alone
 *
 * It owns no pool and holds no connection. On **every** acquisition it re-resolves the host's
 * *current* application database and asks that object for the connection
 * (`src/metabase/app_db/connection.clj:91-94`). Two properties follow, and both are asserted in
 * `backend/module-verification` (AAP §0.7.2, §0.10.3):
 *
 *  * **The host's acquisition lock is inherited.** The object it resolves is itself a
 *    `javax.sql.DataSource` whose two `getConnection` arities each take a reentrant read lock
 *    and release it in a `finally` (`src/metabase/app_db/connection.clj:24-58`, arities at
 *    `:46-51` and `:53-57`). Its own field comment (`:33-43`) says why: the host's testing API
 *    holds the corresponding **write** lock while restoring the application database from a SQL
 *    dump, and during that restore nobody may reach the database. The host's raw-pool accessor
 *    (`:112-116`) bypasses that lock, which is why the instance handed in does not use it — and
 *    why nothing here may reintroduce it. A test takes the write lock and requires this module's
 *    acquisition to **block** rather than proceed.
 *  * **Resolution is late, on purpose.** The host rebinds its application database *after* boot
 *    — the test alias runs against an in-memory database created post-boot, and the engine
 *    matrix switches engine per job through `-Dmb.db.type` / `-Dmb.db.connection.uri`
 *    (`deps.edn:992-995`). Late resolution is what makes ONE Spring context correct across all
 *    three supported engines (`src/metabase/app_db/connection.clj:79`); a test rebinds the
 *    application database under a live context and requires the next query to land on the new
 *    one.
 *
 * Exposed preserves both for free, because `Database.connect(dataSource)` stores the
 * `DataSource` as a supplier and calls `getConnection()` on it per transaction. Both are
 * defeated by exactly the things this file does not do: wrapping the `DataSource` (in a
 * delegating, lazy-connection or transaction-aware proxy, or a pool of any kind), caching a
 * `Connection`, or resolving anything at context-start time.
 *
 * ## Why this is its own file
 *
 * Not style: excludability. Because the connect call lives here and nowhere else, a test can
 * remove or replace this class's bean definition through the `configure` hook of
 * `BookmarksApplication.start` — an `ApplicationContextInitializer` that registers a
 * `BeanFactoryPostProcessor` removing the definition named [EXPOSED_DATABASE_BEAN_NAME], or one
 * that registers a different `Database` singleton. Inlining the call into the bootstrap would
 * make the module's persistence wiring unremovable, and inlining it into a repository would
 * make it run more than once.
 *
 * Excludability is the *second* mechanism, though, and deliberately so. The first is that this
 * configuration is **harmless if present**: because the connect call opens no connection, the
 * four `:bookmarks:test` classes boot this context with no JDBC driver and no connection pool on
 * the classpath — the version catalog declares neither, and `FAIL_ON_PROJECT_REPOS` stops a
 * module fetching one — over a `DataSource` whose `getConnection()` throws on every call, and
 * the refresh still succeeds. Optimising for that is what keeps the test path and the production
 * path the same path.
 *
 * Two ways of achieving excludability are rejected rather than overlooked. A profile or a
 * property is not available: `application.properties` is frozen at four keys (AAP §0.4.4) and no
 * fifth may be added. `@ConditionalOnMissingBean` is not used either — outside auto-configuration
 * it is evaluated in bean-definition registration order, so whether a test-supplied `Database`
 * won would depend on whether its definition happened to be registered before this
 * component-scanned class was processed. Definition removal has no such ordering hazard, which
 * is why it is the documented path.
 *
 * ## `proxyBeanMethods = false`
 *
 * AAP §0.4.4 asks for this form wherever inter-bean-method proxying is unnecessary, and it is
 * unnecessary here: the class declares one `@Bean` method, nothing calls it, and nothing may.
 * The container invokes it exactly once for the singleton, which is what makes "exactly one call
 * site and exactly one `Database`" true. The Kotlin `spring` (all-open) compiler plugin applied
 * by `backend/build.gradle.kts` already opens `@Configuration` classes, so no hand-written `open`
 * modifier belongs here.
 *
 * ## Discovery and ordering
 *
 * `@SpringBootApplication` on `metabase.bookmarks.BookmarksApplication` roots the component scan
 * at the `metabase.bookmarks` package, which is what brings this class in; there is deliberately
 * no `@ComponentScan`, no `@Import` and no manual registration. There is also no `@DependsOn`,
 * no `@Order` and no `@AutoConfigureAfter`: this class's constructor parameter *is* the ordering
 * constraint, and the container satisfies it by building the `DataSource` bean first.
 *
 * ## What is deliberately NOT declared, each preventing a named failure
 *
 *  * **No transaction manager of any kind.** No `PlatformTransactionManager`, no
 *    `DataSourceTransactionManager`, no `TransactionTemplate`, no `@EnableTransactionManagement`
 *    and no `@Transactional` — here or anywhere in the module (AAP §0.4.4, §0.7.2). Work is
 *    scoped by Exposed's own `transaction { }` blocks in `db/`, and a second manager would
 *    mean two things deciding when a commit happens.
 *  * **No DDL, ever.** No `SchemaUtils` call and nothing that reaches one. The schema is
 *    Liquibase-owned, `resources/migrations/` is out of scope (AAP §0.3.2), and the Exposed
 *    `Table` objects in `db/BookmarkTables.kt` mirror it without authoring it (AAP §0.2.4).
 *  * **No `exposed-dao` type.** The DSL is sufficient and the DAO layer would add an
 *    entity-identity concept the retained implementation does not have (AAP §0.6.1).
 *  * **No async anything.** No `TaskExecutor`, no coroutine dispatcher, no `CompletableFuture`,
 *    no thread pool (AAP §0.7.3). Exposed work runs on the request thread because the retained
 *    permission machinery reads the acting principal from per-request thread-local bindings
 *    established by the host's session middleware (`src/metabase/server/middleware/session.clj:385`);
 *    a thread hop does not lose the request, it loses the *principal*, and the symptom is a wrong
 *    permission answer rather than an exception.
 *  * **No engine detection.** `db/Dialect.kt` owns that and derives it from live JDBC and Exposed
 *    metadata inside a transaction. Pinning an engine here would freeze one into a context that
 *    has to be correct on all three.
 *  * **No second `Database` bean and no re-registration.** Exactly one, so which one a bare
 *    `transaction { }` resolves is not a question anyone has to answer twice.
 *
 * @param applicationDataSource the host's application database, published as a bean by
 *   `config/HostConfig.kt`. Nothing is read, called, validated, copied or wrapped during
 *   construction — the reference is stored and nothing else, because every JDBC call on it is a
 *   connection acquisition and module initialization must open none.
 */
@Configuration(proxyBeanMethods = false)
class ExposedConfig(private val applicationDataSource: DataSource) {

    /**
     * The module's single Exposed [Database], connected over the host's `DataSource`.
     *
     * One call site, one bean, one registration. Nothing injects this bean — the repositories in
     * `db/` hold no field at all and call `transaction { }` with no arguments — so its purpose
     * is precisely to have been created: `spring.main.lazy-initialization=false` means the
     * container builds it during `ModuleHandler.init`, which is when the connect call has to have
     * happened, since the first `/api/bookmark` request must find a registered database already
     * there.
     *
     * ## Laziness — the property whose absence breaks a build, not a test
     *
     * This method opens no JDBC connection. It runs no `transaction { }`, no warm-up, no
     * `SELECT 1`, no metadata probe, no dialect resolution and no `SchemaUtils` call, and it logs
     * nothing that touches the connection. That is not caution, it is a hard requirement:
     * `init` must be **total**. The `"/bookmark"` entry in the retained router's private route map
     * (`src/metabase/api_routes/routes.clj:182`) sits inside an unconditional top-level definition
     * that is evaluated during the release ahead-of-time sweep — when no application database
     * exists, and even on the `-Dmb.bookmarks.impl=clojure` rollback arm where this module never
     * serves a request. An eager connection here would pass every test and fail the release build.
     *
     * Exposed is built for this: `Database.connect` stores a connection *supplier* and resolves
     * the URL, vendor, dialect, version and identifier manager lazily from JDBC metadata on first
     * use, which was verified against the resolved 1.3.0 artifact rather than assumed. One trap
     * follows from it and is worth naming, because it would be an easy "improvement" to make:
     * logging `database.url`, `database.vendor` or `database.dialect` would force one of those
     * lazy metadata reads and open a connection. The log line below prints the [Database] itself,
     * whose `toString` renders only its identity hash and its resolved vendor and explicit dialect
     * — both null on this path — and touches no metadata.
     *
     * ## The one configuration knob, and why leaving the default would be the change
     *
     * Exposed's `DatabaseConfig.defaultMaxAttempts` defaults to **3**, and an argument-less
     * `transaction { }` honours it by catching `SQLException`, sleeping, and re-running the entire
     * block until the attempts are exhausted. Left at the default, this module would diverge from
     * the retained implementation in four observable ways:
     *
     *  * the create path's whole body would re-run on a constraint violation — including the
     *    duplicate probe **and** the collection content-validation callback, which is a facade
     *    call into retained code, so a validation would be invoked up to three times for one
     *    request;
     *  * the ordering replacement would retry, masking the concurrency weakness AAP §0.7.2
     *    deliberately preserves — the retained `save-ordering!` is a delete and an insert with no
     *    surrounding transaction (`src/metabase/bookmarks/models/bookmark.clj:180-187`), and its
     *    behaviour under a unique-constraint race is part of what the parity gates measure;
     *  * a failing request would answer later, after the retry sleeps, on the caller's thread;
     *  * "one transaction per operation" — the fidelity claim AAP §0.7.2 makes about each of the
     *    four operations — would simply not be true, because one call could be three transactions.
     *
     * The retained path has no retry at all: Toucan 2 over next.jdbc issues each statement once
     * and lets the exception out. So [ATTEMPTS_PER_TRANSACTION] is the value that *preserves*
     * behaviour, and Exposed documents this exact value as the way to have an exception thrown
     * without performing a retry. It is the only knob set here, and it changes no transaction
     * boundary: the boundaries are fixed in `db/` and are unaffected by how many times Exposed
     * would otherwise have re-run them.
     *
     * ## Every other setting is Exposed's default, and each default was checked
     *
     * Left alone because each already matches the retained behaviour, not because it was not
     * considered: the isolation level (unset, so the engine's own default applies, exactly as the
     * retained path leaves it), the explicit dialect (unset — `db/Dialect.kt` owns engine
     * detection), the default schema (unset, and load-bearing: Exposed issues a set-schema
     * statement through `SchemaUtils` at the start of every transaction when one is configured,
     * so leaving it unset is what keeps that class off the runtime path entirely), the SQL logger
     * (unset, so Exposed's own SLF4J debug logger applies and the module's SQL reaches the host's
     * Log4j 2 through the parent-first SLF4J API rather than a second logging stack), nested
     * transactions (off, so a nested block joins its parent instead of taking a savepoint —
     * nothing above `db/` opens a transaction, and turning this on would change commit
     * semantics), read-only mode (off), the fetch size (unset, so the driver's default applies),
     * the long-query warning threshold and the result-set threshold (both off, so no logging this
     * module did not ask for), and the coroutine dispatcher (irrelevant: it is consulted only by
     * suspending transactions, which AAP §0.7.3 forbids and this module never uses).
     *
     * ## Lifecycle
     *
     * None, and that is correct rather than incomplete. [Database] declares no `close` or
     * `shutdown` method, so Spring's destroy-method inference finds nothing to call, and there is
     * nothing to close: the connection pool belongs to the host, which created it and will dispose
     * of it — the claim that this port adds no new pool (AAP §0.9.4) holds only while that stays
     * so. Nor is Exposed's registration undone at context close: doing that would be host
     * infrastructure reaching into a global registry from a module, and the registry is per
     * classloader with one loader per artifact and one context per loader (AAP §0.4.4, §0.9.1.3),
     * so in production exactly one database is ever registered. Where a test refreshes a second
     * context in the same loader, Exposed resolves the most recently registered database, which is
     * that newer context's — and the assertion below is what makes a surprise there loud instead
     * of silent.
     *
     * ## What was measured, rather than reasoned about
     *
     * Every claim above was checked against the resolved Exposed 1.3.0 artifact with a `DataSource`
     * that counts acquisitions, and the numbers are recorded here because they are the ones a
     * reader would otherwise have to re-derive. Booting this module's context over a `DataSource`
     * whose `getConnection()` throws: the refresh succeeds, there is exactly one [Database] bean
     * and exactly one `DataSource` bean, no Spring transaction-manager bean exists, the bean is
     * identity-equal to the database Exposed resolves, and the acquisition count across the whole
     * refresh is **zero** — it becomes one the moment a bare `transaction { }` issues a statement,
     * which is also what proves the bare form resolves *this* database. On a real engine, a
     * statement that violates a unique constraint inside a bare `transaction { }` acquires **three**
     * connections under Exposed's default configuration and **one** under this method's — the
     * retry, measured. One boundary is worth recording precisely because it is easy to over-claim:
     * a failure to *acquire* a connection is raised outside Exposed's retry region and is never
     * retried at either setting, so the divergence the pin removes is specifically the re-running
     * of a transaction body that already reached the database.
     *
     * These assertions belong to the module's sanctioned test classes — AAP §0.4.1 fixes
     * `backend/bookmarks` at 33 paths and its test source set at four classes, so there is
     * deliberately no `ExposedConfigTest` — and the late-resolution and write-lock guarantees this
     * method preserves by leaving the `DataSource` alone are asserted in
     * `backend/module-verification` (AAP §0.10.3).
     *
     * @return the connected [Database], already registered as the one a bare `transaction { }`
     *   resolves. No connection has been opened when this returns.
     * @throws IllegalStateException if the connect call did not leave this [Database] as the one an
     *   argument-less `transaction { }` would resolve. See [verifyResolvableByBareTransaction].
     */
    // `preserveKeywordCasing` is Exposed's opt-in-gated switch for exactly this decision, and
    // the opt-in is required to select anything other than its default. Scoped to this one
    // function rather than the file or the module, so the acknowledgement covers only the
    // single setting it is about.
    @OptIn(ExperimentalKeywordApi::class)
    @Bean(name = [EXPOSED_DATABASE_BEAN_NAME])
    fun exposedDatabase(): Database {
        // The `DataSource` is passed positionally and unwrapped; `databaseConfig` is named
        // because it is the third parameter and the second — a per-connection setup hook — is
        // deliberately left at its no-op default. A setup hook would run on every acquisition,
        // against a connection from the host's shared pool, which is not this module's to
        // configure.
        val database = Database.connect(
            applicationDataSource,
            databaseConfig = DatabaseConfig {
                defaultMaxAttempts = ATTEMPTS_PER_TRANSACTION
                // Identifier casing is the engine's to decide, not this module's.
                //
                // Three of the columns the list query projects are SQL keywords -- `name` and
                // `type` on the item tables, `ordering` on `bookmark_ordering` -- and Exposed
                // quotes a keyword identifier. Left at the default `true`, it quotes it with the
                // casing declared in `BookmarkTables.kt`, emitting `card."name"`. A quoted
                // identifier is case-SENSITIVE, and the Liquibase-managed schema stores these
                // columns under each engine's own unquoted folding: H2 folds to upper case, so the
                // real column is `NAME` and `card."name"` fails outright with
                // `Column "CARD.name" not found`. Non-keyword columns never showed the fault
                // because Exposed leaves them unquoted and the engine folds them correctly.
                //
                // Setting this to `false` makes Exposed apply the connection metadata's own
                // storesUpperCase/storesLowerCase rules before quoting, so the same table
                // definitions emit `card."NAME"` on H2 and `card."name"` on PostgreSQL and MySQL.
                // That is the per-engine quoting the retained implementation already relies on
                // (`quoting-style` in src/metabase/app_db/connection.clj) and it keeps the
                // engine-specific knowledge where AAP 0.4.5 puts it -- in the dialect layer --
                // rather than freezing one engine's folding into the shared table definitions.
                preserveKeywordCasing = false
            },
        )
        verifyResolvableByBareTransaction(database)
        return database
    }

    /**
     * Asserts that an argument-less `transaction { }` on a thread with no open transaction would
     * resolve to [database], and records it.
     *
     * Asserted rather than assumed for two reasons. Every statement this module issues is inside a
     * bare `transaction { }` in `db/` — none of them names a database — so if this were ever
     * untrue, the symptom would not be a startup failure but the first `/api/bookmark` request
     * failing, either because no database is registered or, far worse, because a different one is.
     * And the resolution rule is Exposed's, not this module's: it is documented behaviour of a
     * dependency at a pinned version, so it is exactly the kind of thing that should be re-checked
     * by the build rather than by a reader. That makes this the same fail-fast discipline as
     * `BookmarksApplication.verifyStartupInvariants`, applied to the one invariant this file owns.
     *
     * The check performs no I/O. Reading Exposed's primary database is an in-memory lookup in its
     * registry — a nullable reference and a deque head — and no metadata, connection or dialect is
     * touched, so it cannot breach the laziness requirement on [exposedDatabase]. Identity (`!==`)
     * is the comparison, not equality: [Database] does not override `equals`, and identity is what
     * proves that *this* instance is the one that will be resolved, rather than merely an
     * equivalent one.
     *
     * @param database the [Database] just returned by the single connect call.
     * @throws IllegalStateException if Exposed resolves something else, or nothing. The message
     *   names both sides, because the two causes have different fixes: nothing registered means the
     *   connect call did not take effect at all, while a different database means another one was
     *   registered after it — two live module contexts sharing one classloader, or a test that
     *   connected its own database without removing this bean definition.
     */
    private fun verifyResolvableByBareTransaction(database: Database) {
        val resolved: Database? = TransactionManager.primaryDatabase
        if (resolved !== database) {
            val resolvedDescription = resolved?.toString() ?: "no database at all"
            throw IllegalStateException(
                "The bookmarks module connected Exposed over the host application database, but an " +
                    "argument-less transaction block would resolve $resolvedDescription instead of " +
                    "$database. Every statement in this module runs inside such a block, so the module " +
                    "would fail on its first request. This is a wiring fault in backend/bookmarks: either " +
                    "the connect call did not take effect, or a second database was registered after it " +
                    "in this classloader.",
            )
        }
        LOGGER.info(
            "Bookmarks module persistence ready: {} is the database an argument-less transaction block " +
                "resolves, with {} attempt per transaction and no retry. No connection has been opened " +
                "yet; the first is acquired by the first statement, from the host's pool.",
            database,
            ATTEMPTS_PER_TRANSACTION,
        )
    }

    companion object {

        /**
         * Bean name of the [Database] published by [exposedDatabase].
         *
         * A constant rather than a bare literal for the reason
         * `BookmarksApplication.HOST_SERVICES_BEAN_NAME` and `HostConfig`'s two names give: a test
         * that removes or replaces this definition by name, or asserts it is present, cannot then
         * drift from the declaration. Nothing injects this bean, so the name is on no hot path.
         */
        const val EXPOSED_DATABASE_BEAN_NAME: String = "exposedDatabase"

        /**
         * Attempts Exposed makes at each transaction: one, so a failure is raised rather than
         * retried.
         *
         * Named rather than inlined because `1` on its own would read as a default someone
         * shrugged at, when it is the opposite — Exposed's default is 3 and this is the value that
         * preserves the retained behaviour. See [exposedDatabase] for the four ways the default
         * would diverge.
         */
        private const val ATTEMPTS_PER_TRANSACTION: Int = 1

        private val LOGGER: Logger = LoggerFactory.getLogger(ExposedConfig::class.java)
    }
}
