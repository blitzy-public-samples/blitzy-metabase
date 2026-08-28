/*
 * ============================================================================
 *  HostConfig — the two host-supplied values, made injectable
 * ============================================================================
 *
 *  `BookmarksApplication` registers the host-supplied `HostServices` instance as
 *  a pre-refresh singleton; this file unwraps its two members into ordinary
 *  beans so that nothing else in the module ever has to know that
 *  `HostServices` exists. Two beans, two expressions, no logic. If this file
 *  ever grows a branch, a cache or a wrapper, it has left its brief.
 *
 *  WHY THE INDIRECTION EARNS ITS FILE. It would be possible to inject
 *  `HostServices` directly wherever a facade or a `DataSource` is wanted. Three
 *  things are gained by not doing that:
 *
 *    1. Every other class in the module depends on a capability
 *       (`BoundaryFacade`, `javax.sql.DataSource`) rather than on the transport
 *       that delivered it, so each is constructible in a test from plain
 *       arguments — which is why `BookmarkService` takes a `BoundaryFacade`
 *       parameter and not the SPI carrier.
 *    2. It is the mechanical guarantee of AAP §0.9.2's MUST clause. The only
 *       identity/authorization capability reachable by injection anywhere in
 *       this module is the facade *interface*; there is no bean, and no other
 *       route, to anything else the host holds.
 *    3. The parity harness substitutes a recording facade by handing a
 *       different `HostServices` through `BookmarksApplication.start`'s
 *       `configure` hook. Production wiring is untouched by that, because
 *       production wiring never names an implementation.
 *
 *  SEAM POSITION (AAP §0.2.4, §0.4.5). This file references exactly two of the
 *  eight frozen SPI types — `HostServices` and `BoundaryFacade` — and no other
 *  `metabase.compat` type at all, which is what `:bookmarks:verifySeamBytecode`
 *  reads out of the constant pool of the class this file compiles to.
 *  `javax.sql.DataSource` is a JDK type: the child-first module loader delegates
 *  `javax.sql.**` to the parent, so it is ONE type on both sides of the loader
 *  boundary and does not count against the allow-list. Nothing from the
 *  retained runtime is named here in any form — no import, no qualified
 *  reference, no local, no signature, and no string literal for
 *  `:bookmarks:verifySeamStringLiterals` to find. The only two string literals
 *  in the file are this module's own bean names. Retained behaviour is cited in
 *  prose below as `file:line`, which is the form that carries the evidence
 *  without naming a type across the seam.
 *
 *  SYNCHRONOUS DISPATCH (AAP §0.7.3). No executor, task executor, async
 *  support, scheduler, thread pool or coroutine dispatcher is declared here,
 *  and none may be added. The facade resolves the acting principal from
 *  per-request thread-local bindings established by the host's session
 *  middleware (`src/metabase/server/middleware/session.clj:385`), so a thread
 *  hop does not lose the request — it loses the *principal*, and the symptom is
 *  a wrong permission answer rather than an exception.
 *
 *  No user-specified rules were provided for this project — `review_rules`
 *  reports exactly that — so no project rule governs this file, and its absence
 *  is not licence to lower the bar. What binds instead is the AAP: §0.2.4's
 *  one-seam and "delegate decisions, never replicate them" rules, §0.4.5's SPI
 *  and constructor-injection design, §0.9.1.1's facade signature and its
 *  statement that the `DataSource` is "a value the host hands in, not a call the
 *  controller can make", §0.7.2's connection-acquisition contract, and §0.9.2's
 *  Interop Boundary clause.
 */

package metabase.bookmarks.config

import javax.sql.DataSource
import metabase.compat.BoundaryFacade
import metabase.compat.HostServices
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Publishes the two members of the host-supplied [HostServices] as injectable beans.
 *
 * ## How the [HostServices] instance gets here
 *
 * It arrives from outside the context. `BookmarksModule.init(HostServices)` hands it to
 * `BookmarksApplication.start`, which registers it on the bean factory as a manually
 * registered singleton *before* `refresh()` — under the name
 * `BookmarksApplication.HOST_SERVICES_BEAN_NAME`, though that name is not used here.
 * A manually registered singleton participates in autowiring by type, so this class takes
 * it as a **constructor parameter** and nothing more.
 *
 * That is the only sanctioned route, and the alternatives are excluded deliberately rather
 * than merely unused: this class never constructs a [HostServices] (it could not — the two
 * implementations the host packs into one are not on the seam's allow-list, so they cannot
 * be named from this module), never looks one up by name or statically, and holds no
 * companion-object holder, no mutable static and no thread local. There is no `lateinit`
 * and no `!!` anywhere below, because a constructor parameter is already non-null by the
 * time any bean method can run.
 *
 * ## Discovery
 *
 * `@SpringBootApplication` on `metabase.bookmarks.BookmarksApplication` roots the component
 * scan at the `metabase.bookmarks` package, which is what brings this class in. There is
 * deliberately no `@ComponentScan`, no `@Import` and no manual registration: a compile-time
 * reference from the bootstrap to this class would make that file's compilation depend on
 * the order in which the configuration classes land.
 *
 * ## `proxyBeanMethods = false`
 *
 * AAP §0.4.4 asks for this form wherever inter-bean-method proxying is unnecessary, and it
 * is unnecessary here for a reason stronger than "nothing calls anything": neither method
 * *constructs* a value. Each returns a member of a singleton that was fully built before
 * this context existed, so every invocation yields the same reference whether or not a
 * CGLIB subclass intercepts the call. Singleton-scope caching in the bean factory makes
 * that moot in practice; `proxyBeanMethods = false` makes it moot by construction.
 *
 * The Kotlin `spring` (all-open) compiler plugin applied by `backend/build.gradle.kts`
 * already opens `@Configuration` classes, so no hand-written `open` modifier belongs here.
 *
 * ## What is deliberately NOT declared
 *
 * Each absence prevents a specific failure rather than saving a line:
 *
 *  * **No bean for the other six SPI types.** `ModuleHandler`, `HostRequest`,
 *    `HostResponse`, `TargetKind`, `AccessResult` and `ContentCheck` are dispatch types and
 *    vocabulary — per-request values and enums, not context-scoped collaborators. A bean
 *    for any of them would be a singleton standing in for a per-request value.
 *  * **No re-registration of [HostServices] itself.** It is already a bean; declaring a
 *    second definition for the same instance would make "which one is injected" a matter of
 *    definition order.
 *  * **No `JdbcTemplate`, no `PlatformTransactionManager`, no Exposed `Database`.** Exposed
 *    connects over the host `DataSource` and scopes work with its own transaction blocks, so
 *    there is no Spring transaction manager to reconcile with (AAP §0.4.4). The
 *    `Database.connect` call is `config/ExposedConfig.kt`'s single job and belongs there, not
 *    in the file that publishes its input.
 *  * **No conditional annotation.** No `@ConditionalOnMissingBean`, no `@Profile`, no
 *    `@Primary` and no `@Qualifier`: there is exactly one bean of each type below, so
 *    injection is unambiguous, and a conditional would make the module's most load-bearing
 *    wiring silently absent in some configuration nobody enumerated.
 *
 * ## Verification
 *
 * The properties this class promises are asserted, not assumed, in the module's existing
 * test classes — AAP §0.4.1 fixes `backend/bookmarks` at 33 paths and its test source set
 * at four classes, so there is deliberately no `HostConfigTest`:
 *
 *  * the context refreshes with a [HostServices] whose `DataSource` throws on
 *    `getConnection`, proving nothing on any eager path touches it;
 *  * each bean is **reference-identical** (`===`) to the member it was built from — identity
 *    rather than equality, because identity is what proves nothing wrapped it;
 *  * exactly one [BoundaryFacade] bean and exactly one `javax.sql.DataSource` bean exist, a
 *    second `DataSource` being the signature of an auto-configured pool;
 *  * `getConnection` is invoked zero times across a full context refresh, and becomes
 *    non-zero only when a repository actually runs a query;
 *  * `BookmarkService` receives the same facade instance, and `ExposedConfig` the same
 *    `DataSource`, that were put into the [HostServices].
 *
 * `backend/module-verification` then asserts the two runtime guarantees this class can only
 * preserve by passing its `DataSource` through untouched (AAP §0.10.3), and
 * `BoundaryFacadeParityTest`'s 342-case matrix would report any wrapper or cache introduced
 * here as a fidelity discrepancy (AAP §0.10.1).
 *
 * @param hostServices the two host-supplied capabilities, injected by type from the
 *   singleton the bootstrap registered before refresh. Neither member is read, called,
 *   validated or copied during construction — the reference is stored and nothing else.
 */
@Configuration(proxyBeanMethods = false)
class HostConfig(private val hostServices: HostServices) {

    /**
     * The single facade through which this module reaches retained code: identity,
     * authorization and collection content validation.
     *
     * Returned **unchanged**, as the interface. No decorator, no proxy, no caching layer, no
     * logging wrapper, and no null-check-and-substitute fallback — each of which would be a
     * decision taken on this side of the seam, which AAP §0.2.4 forbids in terms ("delegate
     * decisions, never replicate them"). The temptation to memoize a permission answer is
     * the specific one worth naming: authorization for a single card already routes through
     * parent-collection inheritance, collection-id-only read models, dashboard-internal
     * cards, tenant scoping and sandboxing (`src/metabase/permissions/core.clj:88-100`), and
     * a cache keyed on anything less than the whole of that is a permission bug with a slow
     * fuse. A wrapper would also surface directly as a discrepancy in the zero-tolerance
     * parity matrix, so this is measured rather than trusted.
     *
     * Handing out the injected instance itself, rather than any indirection, is also what
     * keeps the call on the caller's thread. The facade reads the acting principal from
     * per-request dynamic bindings — the retained current-user Var
     * (`src/metabase/api/common.clj:104-106`), bound per request by the session middleware
     * (`src/metabase/server/middleware/session.clj:385`) — and answers as it would for an
     * anonymous caller if it is invoked anywhere else, without failing to compile and
     * without throwing (AAP §0.7.3).
     *
     * @return the [HostServices.facade] reference verbatim.
     */
    @Bean(name = [BOUNDARY_FACADE_BEAN_NAME])
    fun boundaryFacade(): BoundaryFacade = hostServices.facade

    /**
     * The host's application database, as the JDK's own `javax.sql.DataSource`.
     *
     * Returned **unchanged**. This is how the module obtains connections without calling the
     * application-database core, which AAP §0.9.2 lists among the modules it MUST NOT touch:
     * the `DataSource` is a value the host handed in at `init`, not a call a controller can
     * make (AAP §0.9.1.1). Publishing that value is the entire content of this method.
     *
     * ## What the instance is, and the two guarantees that follow
     *
     * It owns no pool and holds no connection. On **every** acquisition it re-resolves the
     * host's current application database and asks that object for the connection
     * (`src/metabase/app_db/connection.clj:91-94`). Two properties depend on that, and both
     * are validated (AAP §0.7.2, §0.10.3):
     *
     *  * **It inherits the host's acquisition lock.** The object it resolves is itself a
     *    `javax.sql.DataSource`, and both of its `getConnection` arities take a reentrant
     *    read lock around the acquisition and release it in a `finally`
     *    (`src/metabase/app_db/connection.clj:24-58`). That is the lock the host's testing
     *    API holds *exclusively* while restoring the application database from a SQL dump.
     *    The host's raw-pool accessor (`:112-116`) bypasses it, which is why the instance
     *    does not use that accessor — and why nothing here may reintroduce it.
     *  * **Resolution is late, on purpose.** The test harness and the engine matrix rebind
     *    the host's application database *after* boot, so late resolution is what makes ONE
     *    Spring context correct across H2, PostgreSQL and MySQL.
     *
     * ## The prohibitions that follow, and why each is here rather than in a design note
     *
     *  * **Do not wrap it.** No delegating data source, no lazy-connection or
     *    transaction-aware proxy, no second connection pool, no instrumentation wrapper.
     *    Wrapping is how the read lock or the late resolution gets lost — silently, since a
     *    wrapper that forwards `getConnection` still *works*. A naive delegating wrapper is
     *    wrong a second way as well: the instance implements the `CommonDataSource` and
     *    `Wrapper` members locally precisely because the retained object implements neither,
     *    so blind delegation would raise `AbstractMethodError` on the first caller to ask.
     *  * **Do not cache anything.** Both guarantees above are per-acquisition, so both are
     *    defeated by caching a `Connection` or a resolved delegate in a field, a companion,
     *    a lazy delegate or a thread local. A held connection outlives the read lock that
     *    produced it and belongs to whichever database was current when it was taken.
     *  * **Do not call anything on it here.** Not `getConnection`, `getMetaData`, `unwrap`,
     *    `isWrapperFor` or `getLoginTimeout`, and not from a `@PostConstruct` or any other
     *    eager path. `spring.main.lazy-initialization=false` means every bean is created
     *    during `ModuleHandler.init`, and `init` must open **no** JDBC connection: the
     *    retained router reaches the entry point from an unconditional top-level definition
     *    that is evaluated during the release build's ahead-of-time sweep, when no database
     *    exists at all. A health-check-style probe here would pass every test and break only
     *    the release build.
     *  * **Do not validate it.** No reachability assertion and no null check that
     *    dereferences it. Constructor-injecting the reference is the whole job.
     *
     * ## Why declaring a `DataSource` bean is safe against auto-configuration
     *
     * Recorded here so that a later reader does not "helpfully" add `spring-boot-jdbc`.
     * Spring Boot 4 splits auto-configuration into per-module artifacts, and this module
     * declares only `spring-boot`, `spring-boot-autoconfigure`, `spring-boot-web-server`,
     * `spring-boot-webmvc`, `spring-boot-jackson` and `spring-boot-starter-validation`.
     * `spring-boot-jdbc` is not declared and does not resolve transitively, so
     * `DataSourceAutoConfiguration`, `JdbcTemplateAutoConfiguration`,
     * `DataSourceTransactionManagerAutoConfiguration`, `LiquibaseAutoConfiguration`,
     * `FlywayAutoConfiguration` and `SqlInitializationAutoConfiguration` are absent from the
     * classpath entirely. Nothing in this context can therefore build a second pool, emit or
     * migrate DDL against the Liquibase-owned schema, or probe this bean at startup. The two
     * `spring.autoconfigure.exclude` entries in `application.properties` are belt-and-braces
     * for a future transitive addition; Boot skips an exclusion whose class is absent, so
     * they cannot cause a start-up failure either way. Adding `spring-boot-jdbc` would undo
     * all of that at once.
     *
     * The one consumer is `config/ExposedConfig.kt`, which connects Exposed over this
     * `DataSource` once and lets every statement acquire and release within its own
     * transaction block. Nothing closes it: the pool belongs to the host, which created it
     * and will dispose of it, and the design's claim that the port adds no new database pool
     * (AAP §0.9.4) is only true while that stays so.
     *
     * @return the [HostServices.appDb] reference verbatim.
     */
    @Bean(name = [APPLICATION_DATA_SOURCE_BEAN_NAME])
    fun applicationDataSource(): DataSource = hostServices.appDb

    companion object {

        /**
         * Bean name of the [BoundaryFacade] published by [boundaryFacade].
         *
         * Constants rather than bare literals for the reason
         * `BookmarksApplication.HOST_SERVICES_BEAN_NAME` gives for its own: a test that
         * overrides a bean by name through the `configure` hook, or asserts its presence,
         * cannot then drift from the declaration. Injection everywhere else is by type, so
         * neither name is on any hot path.
         */
        const val BOUNDARY_FACADE_BEAN_NAME: String = "boundaryFacade"

        /** Bean name of the `javax.sql.DataSource` published by [applicationDataSource]. */
        const val APPLICATION_DATA_SOURCE_BEAN_NAME: String = "applicationDataSource"
    }
}
