/*
 * backend/module-verification/src/test/kotlin/metabase/verification/BookmarksUnionQueryTest.kt
 *
 * The SQL semantic-identity gate (AAP 0.7.1) and the connection-acquisition gate
 * (AAP 0.7.2), plus the executable home of 1 of the 36 ported parity assertions.
 *
 * WHAT THIS CLASS MEASURES
 * ==================================================================================
 * `GET /api/bookmark`, served by the shaded Kotlin module through
 * `metabase.compat.RingEntryPoint`, against
 * `metabase.bookmarks.models.bookmark/bookmarks-for-user` -- the retained Clojure
 * implementation -- over ONE seeded application database, on each of the three
 * supported engines.
 *
 * The comparison is legitimate because both sides are already normalized. The
 * retained function is typed `:- [:sequential BookmarkResult]`
 * (`src/metabase/bookmarks/models/bookmark.clj:127`) and ends with
 * `(map normalize-bookmark-result)` (`:178`), so it yields unqualified keys, nils
 * dropped, and `id` as `"<type>-<item_id>"` -- the same shape the endpoint puts on
 * the wire.
 *
 * WHAT IS ASSERTED, AND WHAT IS NOT
 * ==================================================================================
 * Assertions are on RESULTS, never on SQL text. AAP 0.2.4 requires semantic rather
 * than textual identity and AAP 0.7.1 gives the reason: HoneySQL 2.7.1350 and
 * Exposed 1.3.0 are independent generators, so "a gate on text would fail on
 * whitespace before it tested behaviour". Both sides' SQL IS captured, into the
 * directory named by `mb.backend.verification.artifacts.dir`, for human
 * side-by-side review. That capture is INFORMATIONAL ONLY: nothing asserts on it,
 * and a failure to capture it cannot fail this class.
 *
 * WHY THE KOTLIN SIDE IS DRIVEN OVER HTTP
 * ==================================================================================
 * Not a stylistic choice. `backend/module-verification/build.gradle.kts` composes
 * this module's test runtime classpath as the retained-Clojure classpath plus
 * `:clojure-compat` plus `test_bridge.clj`'s resource root, and its
 * `verifyTestRuntimeClasspath` gate FAILS THE BUILD if the `:bookmarks` main output,
 * Spring, Jakarta Servlet, Exposed, Jackson 3 or Hibernate Validator appears there.
 * `metabase.bookmarks.db.BookmarksUnionQuery` is therefore not on the classpath and
 * cannot be called: the packaged artifact is reachable only through the Ring entry
 * point. AAP 0.9.1.2 states the intent plainly -- "the absence of the module's own
 * output is what makes the exercise real".
 *
 * THE NON-VACUITY GUARD THIS CLASS CANNOT DO WITHOUT
 * ==================================================================================
 * `src/metabase/api_routes/routes.clj:182-184` mounts `"/bookmark"` as
 *
 *   (+auth (if (= "clojure" (System/getProperty "mb.bookmarks.impl"))
 *            'metabase.bookmarks.api
 *            (RingEntryPoint/ringHandler "/bookmark")))
 *
 * so under `-Dmb.bookmarks.impl=clojure` the HTTP side would BE the retained Clojure
 * implementation and every comparison below would be trivially self-equal -- a green
 * run measuring nothing. [assertTheRouteIsServedByTheKotlinModule] therefore refuses
 * to let that happen, and it runs before the comparison rather than beside it.
 *
 * WHAT THIS CLASS DELIBERATELY DOES NOT COVER
 * ==================================================================================
 * `BookmarkCrossEndpointTest` owns the three cross-endpoint assertions,
 * `ModulePackagingTest` owns packaging, two-artifact discovery, loader isolation and
 * thread-context-classloader behaviour, `RingEntryPointTest` owns the ABI and the
 * scope guard, `ModuleClassLoaderTest` owns the delegation table,
 * `BoundaryFacadeParityTest` owns the 342-case facade matrix, and
 * `BookmarkResultNormalizerTest` owns `normalize-bookmark-result-test`. Result-level
 * SQL parity and connection acquisition are this class's whole remit.
 *
 * WHY EVERY HELPER BELOW IS PRIVATE AND IN THIS ONE FILE
 * ==================================================================================
 * AAP 0.3.1, the 0.4.1 tree and the 0.5.1 table independently fix
 * `:module-verification` at FOUR paths -- this build script and exactly three test
 * classes -- and the four subtree totals sum to the plan's 66. A shared fixture,
 * helper or utility file would make it 67. So the seeder, the canonicalizer, the
 * per-engine expected order, the bridge wrappers and the recording data source are
 * all private members here, at the cost of a little duplication with the siblings.
 * That is the decision, not an oversight.
 *
 * STANDARDS THIS FILE IS HELD TO
 * ==================================================================================
 * `review_rules` reports "No user rules provided", so NO user-specified rule governs
 * this file and none is invented. In their place: AAP 0.9.2's MUST-NOTs -- nothing
 * here touches `permissions`, `session`, `users`, `app-db` core, the query
 * processor, the driver system, any other content-type module or `frontend/`; no
 * JDBC driver is modified or replaced; and NO DDL is issued against the application
 * database, which Liquibase owns (AAP 0.2.4 "no schema authority"). The fixture
 * writes ROWS ONLY. Plus enterprise test practice: deterministic fixtures,
 * guaranteed cleanup, bounded waits rather than unbounded derefs, no shared mutable
 * state with the sibling classes, and no assertion that can pass vacuously.
 *
 * The extra threads used below are TEST DRIVERS, deliberately, and are not an
 * executor inserted between the Ring handler and the controller: AAP 0.2.4's
 * synchronous-dispatch rule is about the dispatch path, and nothing here changes it.
 */
package metabase.verification

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.Keyword
import metabase.compat.AppDbDataSource
import metabase.compat.ClojureRuntime
import metabase.compat.ModuleClassLoader
import java.io.File
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.logging.Logger
import javax.sql.DataSource
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Result-level SQL parity for `/api/bookmark`'s five-branch union query, and the two
 * connection-acquisition properties `metabase.compat.AppDbDataSource` must hold.
 *
 * ## The golden dataset (AAP 0.7.1)
 *
 * One bookmark per type and one ordering row cannot exercise the clause list the
 * query actually contains, so the fixture is built to hit every clause:
 *
 * | Fixture row   | Why it is there                                                      | Ordering |
 * |---------------|----------------------------------------------------------------------|----------|
 * | Card A        | optional projections populated; `card_type` keywordization           | 0        |
 * | Card B        | `description` NULL -> nil-dropping; NO collection -> the join misses | none     |
 * | Dashboard     | the `collection.id IN (...)` disjunction resolving via the DASHBOARD  | 1        |
 * | Collection    | the collection-owned projections, unshadowed                          | 2        |
 * | Document      | the 4th UNION branch and its `document.*` projections                 | none     |
 * | Exploration   | the 5th UNION branch and its `exploration.*` projections              | none     |
 * | 5 archived items, one per type, each bookmarked -- asserted ABSENT              ||
 *
 * Three ordered and three unordered rows, so the two groups interleave and the
 * per-engine NULL position is observable rather than incidental. `created_at` is set
 * explicitly on every bookmark row, so the secondary sort is deterministic rather
 * than insertion-dependent and there is exactly one expected order per engine.
 *
 * ## Two departures from the fixture as first specified, both forced by the schema
 *
 * The brief for this file asked for Card B with `description`, `display` AND `type`
 * all null. Two of those three are impossible, and the code is the authority:
 * `report_card.display` is `character varying(254) NOT NULL`
 * (`resources/migrations/initialization/metabase_postgres.sql`, and
 * `"DISPLAY" CHARACTER VARYING(254) NOT NULL` in `metabase_h2.sql`), and
 * `report_card.type` was added as `varchar(16)` with `defaultValue: "question"` and
 * `nullable: false` (`resources/migrations/001_update_migrations.yaml:5374-5388`).
 * Card B therefore carries `description = NULL` only -- which is the row's
 * load-bearing purpose intact, since nil-dropping is exercised by `description` and
 * the missing collection join is exercised by `collection_id = NULL`.
 *
 * Nil-dropping of `display` and `card_type` is not lost, merely relocated: on the
 * dashboard, collection, document and exploration rows the whole `report_card.*`
 * projection is NULL, so `display` and `card_type` must be absent there.
 * [dropsProjectionsThatDoNotBelongToTheBookmarkedType] asserts exactly that.
 *
 * ## The collection join is sharper than it looks
 *
 * `[:in :collection.id [(h2x/identifier :field :bookmark :collection_id)
 * (h2x/identifier :field :dashboard :collection_id)]]`
 * (`src/metabase/bookmarks/models/bookmark.clj:155-156`) has two arms, and each
 * serves exactly one branch: `bookmark.collection_id` is non-NULL only on the
 * collection branch (`:97`), and `dashboard.collection_id` only once the dashboard
 * join has matched (`:153`). CARD, DOCUMENT and EXPLORATION bookmarks therefore
 * never resolve a collection at all. Card A is deliberately placed INSIDE the
 * dashboard's official collection so that
 * [cardBookmarksDoNotInheritTheirCollection] fails if a port ever widens that `IN`
 * list -- the card row would suddenly grow an `authority_level`.
 *
 * ## `created_at` is not in the payload, and that is not an omission
 *
 * `normalize-bookmark-result` ends with
 * `select-keys [:item_id :type :name :card_type :description :display
 * :authority_level :is_remote_synced]` then `assoc :id`
 * (`src/metabase/bookmarks/models/bookmark.clj:68-70`), so `created_at` is dropped
 * from every row even though it drives the ORDER BY. The canonicalizer keeps a
 * temporal branch so that a timestamp appearing on ONE side could never be mistaken
 * for a match, and [omitsCreatedAtFromEveryRow] asserts it appears on neither.
 */
@Suppress("LargeClass")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("SQL semantic identity for /api/bookmark's union query, and app-db connection acquisition")
class BookmarksUnionQueryTest {

    // =============================================================================
    // Region 1 -- Clojure interop plumbing
    // =============================================================================
    //
    // Every handle is resolved LAZILY. JUnit constructs the test instance before
    // `@BeforeAll` runs, and `ClojureRuntime.fn` both loads the namespace and asserts
    // the var is bound -- work that must happen after the application database is up,
    // not while the instance is being built. AAP 0.5.2 names
    // `backend/module-verification` explicitly in its TEST-ONLY Clojure allow-list;
    // nothing here ships on any production classpath.

    /** `metabase.bookmarks.models.bookmark/bookmarks-for-user` -- the reference implementation. */
    private val bookmarksForUserFn: IFn by lazy { ClojureRuntime.fn(BOOKMARK_MODEL_NS, BOOKMARKS_FOR_USER_VAR) }

    /** `metabase.test/user-http-request` -- a plain `IFn` (`test/metabase/test/data/users.clj:225-232`). */
    private val userHttpRequestFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, USER_HTTP_REQUEST_VAR) }

    /** `metabase.test/user->id`. */
    private val userToIdFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, USER_TO_ID_VAR) }

    /** `metabase.test.initialize/initialize-if-needed!` -- variadic and internally guarded. */
    private val initializeIfNeededFn: IFn by lazy { ClojureRuntime.fn(TEST_INITIALIZE_NS, INITIALIZE_IF_NEEDED_VAR) }

    /** `metabase.app-db.core/db-type` -- `:h2`, `:mysql` or `:postgres`. */
    private val dbTypeFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CORE_NS, DB_TYPE_VAR) }

    /** `metabase.app-db.core/do-with-application-db` -- the plain-function form of `with-application-db`. */
    private val doWithApplicationDbFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CORE_NS, DO_WITH_APPLICATION_DB_VAR) }

    /** `metabase.app-db.connection/application-db` -- the PUBLIC constructor; the record factories are private. */
    private val applicationDbFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CONNECTION_NS, APPLICATION_DB_FN) }

    /** `toucan2.tools.with-temp/with-temp-defaults` -- the per-model default attributes `with-temp` uses. */
    private val withTempDefaultsFn: IFn by lazy { ClojureRuntime.fn(WITH_TEMP_NS, WITH_TEMP_DEFAULTS_VAR) }

    /** `toucan2.core/insert-returning-instances!`. */
    private val insertReturningInstancesFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, INSERT_RETURNING_INSTANCES_VAR) }

    /** `toucan2.core/insert!`. */
    private val insertFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, INSERT_VAR) }

    /** `toucan2.core/delete!` -- model-aware, so a model's own dependent cleanup runs. */
    private val deleteFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, DELETE_VAR) }

    /** `toucan2.core/select-one`. */
    private val selectOneFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, SELECT_ONE_VAR) }

    /**
     * `toucan2.core/query-one` -- raw Honey SQL, for the two statements that must bypass
     * every model hook. `test/metabase/test/util.clj:933-935` uses it the same way, so
     * DML through this var is a precedented path rather than a guess.
     */
    private val queryOneFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, QUERY_ONE_VAR) }

    /** `metabase.util.json/encode` -- the host's own JSON encoder, i.e. the wire projection. */
    private val jsonEncodeFn: IFn by lazy { ClojureRuntime.fn(JSON_NS, JSON_ENCODE_VAR) }

    /** `metabase.util.json/decode+kw`. */
    private val jsonDecodeKwFn: IFn by lazy { ClojureRuntime.fn(JSON_NS, JSON_DECODE_KW_VAR) }

    /** `metabase.compat.test-bridge/do-with-session-principal` -- one of the eight frozen wrappers. */
    private val bridgeSessionPrincipalFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, DO_WITH_SESSION_PRINCIPAL_VAR) }

    private val applyFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "apply") }
    private val hashMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "hash-map") }
    private val vectorFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "vector") }
    private val mergeFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "merge") }
    private val assocFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "assoc") }
    private val getFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "get") }

    /** `:data-source`, the [ApplicationDB][APP_DB_CONNECTION_NS] field the SQL capture swaps out. */
    private val dataSourceKeyword: Any by lazy { ClojureRuntime.keyword(null, "data-source") }

    /** `:lock`, the record's `ReentrantReadWriteLock` (`src/metabase/app_db/connection.clj:44,89`). */
    private val lockKeyword: Any by lazy { ClojureRuntime.keyword(null, "lock") }

    /** `:id`, read off inserted instances. */
    private val idKeyword: Any by lazy { ClojureRuntime.keyword(null, "id") }

    /** `:archived`, read back when verifying the archived fixture rows. */
    private val archivedKeyword: Any by lazy { ClojureRuntime.keyword(null, "archived") }

    // -----------------------------------------------------------------------------
    // Callback adapters. Identical in shape to the sibling harnesses, for the same
    // reason: without the box, a wrapper that returned `nil` and a wrapper that never
    // invoked the callback at all would be indistinguishable, and the second is a real
    // failure mode. A non-null Boxed coming back is the proof the body ran.
    // -----------------------------------------------------------------------------

    /** Carries a callback's value, `null` included, back out through a Clojure wrapper. */
    private class Boxed<out T>(val value: T)

    /** Adapts a zero-argument Kotlin body to the `IFn` a `do-with-*` wrapper invokes. */
    private class Thunk<out T>(private val body: () -> T) : AFn() {
        override fun invoke(): Any = Boxed(body())
    }

    /** Unwraps what a Clojure wrapper returned, failing loudly if the callback never ran. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> unbox(returned: Any?, wrapper: String): T {
        val boxed = returned as? Boxed<T>
            ?: fail(
                "`$wrapper` returned ${describe(returned)} instead of the callback's boxed value. Its " +
                    "contract is to invoke the callback exactly once and return whatever the callback " +
                    "returned, so either the callback never ran -- in which case everything routed " +
                    "through it asserted nothing -- or its return value changed.",
            )
        return boxed.value
    }

    /** A short, safe description of an unexpected value, for failure messages. */
    private fun describe(value: Any?): String =
        if (value == null) {
            "nil"
        } else {
            "a ${value.javaClass.name} (${value.toString().take(MAX_DESCRIBED_LENGTH)})"
        }

    // -----------------------------------------------------------------------------
    // Clojure collection builders.
    //
    // Built through `clojure.core/apply` over `hash-map` and `vector` rather than
    // through `clojure.lang.PersistentHashMap` or `clojure.lang.RT`: those are
    // documented implementation detail, while `IFn` and the `clojure.core` vars are the
    // stable interop surface (see the header of `ClojureRuntime.kt`). `apply` seqs a
    // `java.util.List` happily, so a Kotlin list is all that is needed.
    // -----------------------------------------------------------------------------

    /** `(hash-map k1 v1 k2 v2 ...)` from Kotlin pairs. */
    private fun clojureMap(vararg entries: Pair<Any, Any?>): Any {
        val flattened = ArrayList<Any?>(entries.size * 2)
        entries.forEach { (key, value) ->
            flattened.add(key)
            flattened.add(value)
        }
        return applyFn.invoke(hashMapFn, flattened)
            ?: fail("`clojure.core/apply` over `hash-map` returned nil for ${entries.size} entries.")
    }

    /** `(vector e1 e2 ...)` from Kotlin values. */
    private fun clojureVector(vararg elements: Any?): Any =
        applyFn.invoke(vectorFn, elements.toMutableList())
            ?: fail("`clojure.core/apply` over `vector` returned nil for ${elements.size} elements.")

    /** A `:model/<Name>` keyword. */
    private fun modelKeyword(name: String): Any = ClojureRuntime.keyword(MODEL_KEYWORD_NS, name)

    /** An unqualified keyword, e.g. `:rasta` or `:get`. */
    private fun keyword(name: String): Any = ClojureRuntime.keyword(null, name)

    /** Reads `key` off a Clojure map or record through `clojure.core/get`. */
    private fun valueAt(source: Any?, key: Any): Any? = getFn.invoke(source, key)

    /** Reads an id off an inserted instance. Engines return `Integer` or `Long`, so never cast. */
    private fun idOf(instance: Any?, what: String): Long =
        (valueAt(instance, idKeyword) as? Number)?.toLong()
            ?: fail("Inserted $what carries no numeric `:id`; got ${describe(valueAt(instance, idKeyword))}.")

    /** The name of a Clojure keyword, for the engine and for defensive value canonicalization. */
    private fun keywordName(value: Any?): String =
        (value as? Keyword)?.name
            ?: fail("Expected a clojure.lang.Keyword, got ${describe(value)}.")

    /** Runs [body] with `:rasta` as the acting principal, established by the real session middleware. */
    private fun <T> withRastaPrincipal(body: () -> T): T =
        unbox(
            bridgeSessionPrincipalFn.invoke(TEST_USER_RASTA, Thunk(body)),
            "$BRIDGE_NS/$DO_WITH_SESSION_PRINCIPAL_VAR",
        )

    // =============================================================================
    // Region 2 -- the retained test host, the engine, and the route guard
    // =============================================================================

    /**
     * Brings the retained harness up once, before anything else runs.
     *
     * ## Namespaces first, initialization second -- and the order is not cosmetic
     *
     * This was established the hard way, so it is recorded rather than left to be
     * rediscovered. `metabase.test.initialize/initialize-if-needed!` runs each step on a
     * bounded future and, on failure, calls `(System/exit -1)` when
     * `metabase.config.core/is-test?` (`test/metabase/test/initialize.clj:45-49`) -- so a
     * step that fails does not fail a test, it KILLS the test JVM, and Gradle reports only
     * "Process 'Gradle Test Executor 1' finished with non-zero exit value 255".
     *
     * The step that is exposed to this is `:test-users`. It creates the four test users
     * through `metabase.test.data.users/fetch-or-create-user!`
     * (`test/metabase/test/data/users.clj:60-72`), whose `:model/AuthIdentity` insert runs
     * a `before-insert` hook that dispatches `metabase.auth-identity.provider/validate` on
     * `:provider/password`. That method is registered in
     * `metabase.auth-identity.providers.password` (`:26`), which nothing on the path from
     * `metabase.test.initialize` requires -- it is reached only through
     * `metabase.auth-identity.init` (`:3-4`), one of the module init namespaces that
     * `metabase.core.init` aggregates. Initializing before that graph is loaded therefore
     * dies with "No matching validate method for dispatch value :provider/password".
     *
     * Requiring `metabase.test` first is the fix, and it is the principled one rather than
     * a targeted patch: `test/metabase/test.clj` requires `metabase.core.init`, so it is
     * the same entry point through which the retained Clojure suite gets its init graph.
     * One require, and every `*.init` namespace the harness depends on is loaded.
     *
     * ## The five steps
     *
     *  1. `require metabase.test`, for the reason above.
     *  2. `require metabase.test.util`. Its `set-with-temp-defaults!`
     *     (`test/metabase/test/util.clj:436-442`) REGISTERS the `with-temp-defaults`
     *     methods for `:model/Card`, `:model/Collection`, `:model/Dashboard`,
     *     `:model/Document` and `:model/Exploration`. Resolving
     *     `toucan2.tools.with-temp/with-temp-defaults` does not load it, so without this
     *     the seeder would meet a bare multimethod with no matching method. Redundant if
     *     step 1 already pulled it in, and free when it did.
     *  3. `initialize-if-needed! :db :test-users :web-server`. Liquibase creates every
     *     table -- nothing here issues DDL (AAP 0.2.4 "no schema authority") -- the test
     *     users come from the `test/metabase/test/initialize` tree, and `:web-server`
     *     completes the initialization status that the session middleware requires before
     *     it will resolve a principal at all.
     *     `metabase.test.data.users/user-request` asks for exactly these three steps
     *     (`test/metabase/test/data/users.clj:211`), so asking here only moves the cost
     *     off the first HTTP call and surfaces a broken harness in `@BeforeAll`.
     *  4. One bridge call, made HERE rather than left to the first test. Every public
     *     bridge function runs `ensure-harness!`, which completes the initialization status
     *     and warms the cached session tokens -- but only when it is not already inside a
     *     transaction. `@BeforeAll` is the last point at which that is guaranteed.
     *  5. The route guard, so a misconfigured run fails on the first thing it does rather
     *     than passing fifteen vacuous comparisons.
     */
    @BeforeAll
    fun bringUpTheRetainedHarness() {
        ClojureRuntime.require(TEST_NS)
        ClojureRuntime.require(TEST_UTIL_NS)
        initializeIfNeededFn.invoke(
            keyword(INITIALIZE_STEP_DB),
            keyword(INITIALIZE_STEP_TEST_USERS),
            keyword(INITIALIZE_STEP_WEB_SERVER),
        )
        withRastaPrincipal { }
        assertTheRouteIsServedByTheKotlinModule()
    }

    /**
     * The application-database engine, as the retained code sees it: `h2`, `mysql` or
     * `postgres`.
     *
     * Read from `metabase.app-db.core/db-type` rather than from `mb.db.type`, because
     * that is the value `bookmarks-union-query` itself branches on (`:74`) and the value
     * the ORDER BY direction is chosen by (`:172-177`). MariaDB is treated as MySQL
     * throughout (AAP 0.4.2), which is also what `db-type` reports for it.
     */
    private val engine: String by lazy { keywordName(dbTypeFn.invoke()) }

    /** `(mt/user->id :rasta)`. Ids arrive as `Integer` or `Long` depending on the engine. */
    private val rastaId: Long by lazy {
        (userToIdFn.invoke(keyword(TEST_USER_RASTA)) as? Number)?.toLong()
            ?: fail("`$TEST_NS/$USER_TO_ID_VAR` returned no numeric id for `:$TEST_USER_RASTA`.")
    }

    /**
     * Refuses to run the comparison against the implementation it is supposed to be
     * comparing AGAINST.
     *
     * `src/metabase/api_routes/routes.clj:182-184` selects the retained Clojure handler
     * when `mb.bookmarks.impl` is exactly `"clojure"`, and the Kotlin entry point
     * otherwise. `backend/module-verification/build.gradle.kts` forwards that property
     * into the test JVM on purpose -- it is the rollback switch of AAP 0.5.2 -- so it CAN
     * be set here, and if it were, `GET /api/bookmark` would be served by
     * `metabase.bookmarks.api` and every comparison below would be Clojure against
     * Clojure: perfectly green, and evidence of nothing.
     *
     * Two facts together settle which arm is live, and both are checked rather than
     * assumed: the property is not `"clojure"`, and `ModuleClassLoader` can actually
     * locate the shaded artifact the other arm needs. Packaging itself is
     * `ModulePackagingTest`'s remit and is not re-litigated here -- this is only the
     * minimum needed to know what answered the request.
     */
    private fun assertTheRouteIsServedByTheKotlinModule() {
        val impl = System.getProperty(BOOKMARKS_IMPL_PROPERTY)
        assertTrue(
            impl != ROLLBACK_IMPL_CLOJURE,
            "-D$BOOKMARKS_IMPL_PROPERTY=$ROLLBACK_IMPL_CLOJURE is set, so " +
                "src/metabase/api_routes/routes.clj:182-184 mounts the RETAINED Clojure handler at " +
                "/api/bookmark. This class would then compare `metabase.bookmarks.api` against " +
                "`$BOOKMARK_MODEL_NS/$BOOKMARKS_FOR_USER_VAR` -- the same implementation on both sides -- " +
                "and pass vacuously. Run the rollback leg as the retained Clojure suite (AAP 0.10.3), " +
                "not as this class.",
        )
        val artifact = runCatching { ModuleClassLoader.locateModuleArtifact(ROUTE_PREFIX) }
            .getOrElse { failure ->
                fail(
                    "`ModuleClassLoader.locateModuleArtifact(\"$ROUTE_PREFIX\")` could not resolve the " +
                        "shaded bookmarks artifact, so nothing can be serving /api/bookmark from Kotlin: " +
                        "${failure.javaClass.name}: ${failure.message}. `:module-verification:test` depends " +
                        "on `:bookmarks:shadowJar` and `:bookmarks:publishToMavenLocal` (AAP 0.6.3), so run " +
                        "`bb backend-publish` if this is a bare JUnit invocation.",
                )
            }
        assertNotNull(
            artifact,
            "`ModuleClassLoader.locateModuleArtifact(\"$ROUTE_PREFIX\")` returned no URL for the shaded " +
                "module artifact.",
        )
    }

    /**
     * Where the informational SQL capture is written.
     *
     * `backend/module-verification/build.gradle.kts` sets
     * `mb.backend.verification.artifacts.dir` and declares the directory a task output,
     * so a CI run keeps the capture alongside the JUnit XML. Falling back to the temp
     * directory keeps a bare JUnit invocation working; nothing asserts on the file, so a
     * fallback location costs nothing.
     */
    private val artifactsDirectory: File by lazy {
        val configured = System.getProperty(ARTIFACTS_DIR_PROPERTY)?.trim()?.takeIf(String::isNotEmpty)
        val directory = if (configured != null) {
            File(configured)
        } else {
            File(System.getProperty("java.io.tmpdir"), "mb-backend-verification-artifacts")
        }
        directory.mkdirs()
        directory
    }

    // =============================================================================
    // Region 3 -- the golden dataset: what it contains, how it is written, how it goes
    // =============================================================================

    /**
     * One row the query is expected to return, with the exact payload it must carry.
     *
     * [payload] is the WHOLE canonical row -- every key that must be present and no key
     * that must not be. Asserting against an explicit payload rather than only
     * cross-checking the two implementations is what keeps this gate from degenerating
     * into "the two sides agree", which two implementations sharing one wrong
     * assumption would also satisfy.
     */
    /** Stable handles on the six active fixture rows, so an assertion names the row it means. */
    private enum class FixtureKey { CARD_A, CARD_B, DASHBOARD, COLLECTION, DOCUMENT, EXPLORATION }

    @Suppress("LongParameterList")
    private class ExpectedRow(
        val key: FixtureKey,
        val label: String,
        val type: String,
        val itemId: Long,
        val ordering: Int?,
        val createdAt: OffsetDateTime,
        fields: Map<String, Any?>,
    ) {
        val payload: Map<String, Any?> =
            LinkedHashMap<String, Any?>().apply {
                put(KEY_ID, "$type-$itemId")
                put(KEY_TYPE, type)
                put(KEY_ITEM_ID, itemId)
                putAll(fields)
            }

        override fun toString(): String = label
    }

    /**
     * The seeded fixture, as an immutable description of what the query should now see.
     *
     * [expected] is already in the order the DETECTED engine must produce; [archived]
     * maps each bookmark type to the id of the archived item bookmarked for that type,
     * so their absence can be asserted individually rather than inferred from a row
     * count.
     */
    private class GoldenDataset(
        val token: String,
        val expected: List<ExpectedRow>,
        val archived: Map<String, Long>,
    ) {
        /** The six active rows by handle, so an assertion can name Card A rather than find it. */
        val byKey: Map<FixtureKey, ExpectedRow> = expected.associateBy(ExpectedRow::key)

        /** [expected]'s compound ids, in the engine's expected order. */
        val expectedIdentities: List<String> = expected.map { "${it.type}-${it.itemId}" }

        /** The expected payloads, in the engine's expected order -- the whole contract in one value. */
        val expectedPayloads: List<Map<String, Any?>> = expected.map(ExpectedRow::payload)

        /** One expected row, or a failure naming the handle that is missing. */
        fun row(key: FixtureKey): ExpectedRow =
            byKey[key] ?: error("The golden dataset has no $key row; the fixture builder changed shape.")
    }

    /**
     * Writes the golden dataset, runs [body] against it, and removes every row it wrote.
     *
     * ## Committed rows, deliberately, and not `with-temp`
     *
     * `with-temp` is not usable here even though it is the repository's habit. The
     * Kotlin module acquires its OWN connection from the pool through
     * `metabase.compat.AppDbDataSource`, so it can only see COMMITTED data -- and while
     * toucan2 1.0.572's `with-temp` does not in fact open a transaction, depending on
     * that is depending on an implementation detail of a dependency for the visibility
     * of the entire fixture. Plain inserts plus precise deletion make the requirement
     * explicit instead.
     *
     * ## Cleanup cannot mask a failure
     *
     * A `finally` that throws destroys the exception already in flight, which turns a
     * real parity failure into a confusing cleanup error. So the body's outcome is
     * captured first; a cleanup failure is attached as a suppressed exception when the
     * body already failed, and is raised on its own when it did not. Either way a leak
     * is visible, and never at the price of the finding that mattered.
     *
     * ## Serial execution is a precondition, not a preference
     *
     * The sweep removes every `:rasta` bookmark row so the expected row set is exactly
     * the fixture's. `backend/module-verification/build.gradle.kts` sets
     * `maxParallelForks = 1` and JUnit runs sequentially by default, so this class never
     * overlaps its siblings. It must not be made parallel -- which is also the
     * requirement `metabase.test.util/do-with-model-cleanup` states for itself
     * (`test/metabase/test/util.clj:916`).
     */
    private fun <T> withGoldenDataset(body: (GoldenDataset) -> T): T {
        sweepBookmarkRows()
        val token = "mb-golden-" + UUID.randomUUID().toString().take(TOKEN_LENGTH)
        val created = CreatedRows()
        val outcome = runCatching { body(seed(token, created)) }
        val cleanup = runCatching { removeCreatedRows(created) }
        outcome.exceptionOrNull()?.let { primary ->
            cleanup.exceptionOrNull()?.let(primary::addSuppressed)
            throw primary
        }
        cleanup.getOrThrow()
        return outcome.getOrThrow()
    }

    /** Ids written by [seed], in the order they must be deleted. */
    private class CreatedRows {
        val cardIds: MutableList<Long> = mutableListOf()
        val dashboardIds: MutableList<Long> = mutableListOf()
        val documentIds: MutableList<Long> = mutableListOf()
        val explorationIds: MutableList<Long> = mutableListOf()
        val collectionIds: MutableList<Long> = mutableListOf()
    }

    /**
     * Writes the six active bookmarks, the five archived items and the three ordering
     * rows, and returns the expected result in the detected engine's order.
     *
     * Every constraint the schema imposes is respected rather than discovered: the five
     * per-table `(user_id, item_id)` unique constraints are satisfied because every item
     * is freshly created; `unique_bookmark_user_id_type_item_id` because each (type,
     * item) pair appears once; and `unique_bookmark_user_id_ordering`
     * (`resources/migrations/initialization/metabase_postgres.sql:2414-2418`) because the
     * three `ordering` values are 0, 1 and 2 -- distinct per user, which is the whole
     * reason they are those numbers.
     */
    @Suppress("LongMethod")
    private fun seed(token: String, created: CreatedRows): GoldenDataset {
        // ---- collections -------------------------------------------------------
        // The official collection holds Card A, the Dashboard, the Document and the
        // Exploration. Only the DASHBOARD may inherit its authority_level, because
        // `collection.id IN (bookmark.collection_id, dashboard.collection_id)` has no arm
        // that reaches a card's, a document's or an exploration's collection. Putting the
        // other three in the same collection is what makes that assertion sharp.
        val officialCollectionId = insertModelRow(
            MODEL_COLLECTION,
            keyword(KEY_NAME) to "$token official collection",
            keyword(KEY_DESCRIPTION) to OFFICIAL_COLLECTION_DESCRIPTION,
        )
        created.collectionIds += officialCollectionId
        // `authority_level` is set with raw Honey SQL rather than at insert so the value
        // cannot be filtered by a premium-feature gate on the model's write path. The
        // query reads the column; this writes the column.
        updateColumn(TABLE_COLLECTION, KEY_AUTHORITY_LEVEL, AUTHORITY_LEVEL_OFFICIAL, officialCollectionId)

        val bookmarkedCollectionId = insertModelRow(
            MODEL_COLLECTION,
            keyword(KEY_NAME) to "$token bookmarked collection",
            keyword(KEY_DESCRIPTION) to BOOKMARKED_COLLECTION_DESCRIPTION,
            keyword(KEY_IS_REMOTE_SYNCED) to true,
        )
        created.collectionIds += bookmarkedCollectionId

        val archivedCollectionId = insertModelRow(
            MODEL_COLLECTION,
            keyword(KEY_NAME) to "$token archived collection",
        )
        created.collectionIds += archivedCollectionId
        archive(MODEL_COLLECTION, TABLE_COLLECTION, archivedCollectionId)

        // ---- the five active items ---------------------------------------------
        // Card A: every optional projection populated, and `type = model` so the
        // keywordization at models/bookmark.clj:66 is observable as "model" on the wire.
        val cardAId = insertModelRow(
            MODEL_CARD,
            keyword(KEY_NAME) to "$token card A",
            keyword(KEY_DESCRIPTION) to CARD_A_DESCRIPTION,
            keyword(KEY_DISPLAY) to keyword(CARD_A_DISPLAY),
            keyword(KEY_TYPE) to keyword(CARD_A_TYPE),
            keyword(KEY_COLLECTION_ID) to officialCollectionId,
        )
        created.cardIds += cardAId

        // Card B: `description` omitted, so the column is NULL and nil-dropping is
        // observable; and NO collection, so the collection LEFT JOIN misses and the
        // `OR archived IS NULL` arm is required for the row to survive at all.
        // `display` and `type` are NOT NULL in the schema and are therefore supplied --
        // see the class comment for why the brief's "all three null" is unbuildable.
        val cardBId = insertModelRow(
            MODEL_CARD,
            keyword(KEY_NAME) to "$token card B",
            keyword(KEY_DISPLAY) to keyword(CARD_B_DISPLAY),
            keyword(KEY_TYPE) to keyword(CARD_B_TYPE),
        )
        created.cardIds += cardBId

        val dashboardId = insertModelRow(
            MODEL_DASHBOARD,
            keyword(KEY_NAME) to "$token dashboard",
            keyword(KEY_DESCRIPTION) to DASHBOARD_DESCRIPTION,
            keyword(KEY_COLLECTION_ID) to officialCollectionId,
        )
        created.dashboardIds += dashboardId

        val documentId = insertModelRow(
            MODEL_DOCUMENT,
            keyword(KEY_NAME) to "$token document",
            keyword(KEY_COLLECTION_ID) to officialCollectionId,
        )
        created.documentIds += documentId

        val explorationId = insertModelRow(
            MODEL_EXPLORATION,
            keyword(KEY_NAME) to "$token exploration",
            keyword(KEY_DESCRIPTION) to EXPLORATION_DESCRIPTION,
            keyword(KEY_COLLECTION_ID) to officialCollectionId,
        )
        created.explorationIds += explorationId

        // ---- one archived item per type ----------------------------------------
        // Each is bookmarked, so each of the five ANDed archived predicates
        // (models/bookmark.clj:163-166) has something to filter. All five sit in the Root
        // Collection, which keeps the deletion order trivial and makes the archived flag
        // the only reason they are excluded.
        val archivedCardId = insertModelRow(MODEL_CARD, keyword(KEY_NAME) to "$token archived card")
        created.cardIds += archivedCardId
        archive(MODEL_CARD, TABLE_CARD, archivedCardId)

        val archivedDashboardId = insertModelRow(MODEL_DASHBOARD, keyword(KEY_NAME) to "$token archived dashboard")
        created.dashboardIds += archivedDashboardId
        archive(MODEL_DASHBOARD, TABLE_DASHBOARD, archivedDashboardId)

        val archivedDocumentId = insertModelRow(MODEL_DOCUMENT, keyword(KEY_NAME) to "$token archived document")
        created.documentIds += archivedDocumentId
        archive(MODEL_DOCUMENT, TABLE_DOCUMENT, archivedDocumentId)

        val archivedExplorationId =
            insertModelRow(MODEL_EXPLORATION, keyword(KEY_NAME) to "$token archived exploration")
        created.explorationIds += archivedExplorationId
        archive(MODEL_EXPLORATION, TABLE_EXPLORATION, archivedExplorationId)

        // ---- the eleven bookmark rows ------------------------------------------
        // `created_at` is explicit on every one, so the secondary sort is deterministic
        // rather than insertion-dependent. Only the relative order matters, which is what
        // makes this safe across the three engines' `created_at` types (AAP 0.4.2):
        // PostgreSQL and H2 store a zoned value and MySQL a naive `timestamp(6)`, so an
        // engine may shift every value by one constant offset without changing any
        // comparison below.
        val base = OffsetDateTime.of(2026, 1, 15, 12, 0, 0, 0, ZoneOffset.UTC)
        val cardACreatedAt = base.plusMinutes(20)
        val cardBCreatedAt = base.plusMinutes(50)
        val dashboardCreatedAt = base.plusMinutes(10)
        val collectionCreatedAt = base
        val documentCreatedAt = base.plusMinutes(40)
        val explorationCreatedAt = base.plusMinutes(30)

        insertBookmark(MODEL_CARD_BOOKMARK, KEY_CARD_ID, cardAId, cardACreatedAt)
        insertBookmark(MODEL_CARD_BOOKMARK, KEY_CARD_ID, cardBId, cardBCreatedAt)
        insertBookmark(MODEL_DASHBOARD_BOOKMARK, KEY_DASHBOARD_ID, dashboardId, dashboardCreatedAt)
        insertBookmark(MODEL_COLLECTION_BOOKMARK, KEY_COLLECTION_ID, bookmarkedCollectionId, collectionCreatedAt)
        insertBookmark(MODEL_DOCUMENT_BOOKMARK, KEY_DOCUMENT_ID, documentId, documentCreatedAt)
        insertBookmark(MODEL_EXPLORATION_BOOKMARK, KEY_EXPLORATION_ID, explorationId, explorationCreatedAt)

        insertBookmark(MODEL_CARD_BOOKMARK, KEY_CARD_ID, archivedCardId, base.minusMinutes(10))
        insertBookmark(MODEL_DASHBOARD_BOOKMARK, KEY_DASHBOARD_ID, archivedDashboardId, base.minusMinutes(20))
        insertBookmark(MODEL_COLLECTION_BOOKMARK, KEY_COLLECTION_ID, archivedCollectionId, base.minusMinutes(30))
        insertBookmark(MODEL_DOCUMENT_BOOKMARK, KEY_DOCUMENT_ID, archivedDocumentId, base.minusMinutes(40))
        insertBookmark(MODEL_EXPLORATION_BOOKMARK, KEY_EXPLORATION_ID, archivedExplorationId, base.minusMinutes(50))

        // ---- three ordering rows, so ordered and unordered rows interleave -------
        insertOrdering(TYPE_CARD, cardAId, 0)
        insertOrdering(TYPE_DASHBOARD, dashboardId, 1)
        insertOrdering(TYPE_COLLECTION, bookmarkedCollectionId, 2)

        val rows = listOf(
            ExpectedRow(
                key = FixtureKey.CARD_A,
                label = "Card A (ordered 0, all optional projections populated)",
                type = TYPE_CARD,
                itemId = cardAId,
                ordering = 0,
                createdAt = cardACreatedAt,
                // No authority_level and no is_remote_synced: the card branch never
                // resolves a collection, even though this card sits in the official one.
                fields = mapOf(
                    KEY_NAME to "$token card A",
                    KEY_CARD_TYPE to CARD_A_TYPE,
                    KEY_DESCRIPTION to CARD_A_DESCRIPTION,
                    KEY_DISPLAY to CARD_A_DISPLAY,
                ),
            ),
            ExpectedRow(
                key = FixtureKey.CARD_B,
                label = "Card B (unordered, description NULL, no collection)",
                type = TYPE_CARD,
                itemId = cardBId,
                ordering = null,
                createdAt = cardBCreatedAt,
                fields = mapOf(
                    KEY_NAME to "$token card B",
                    KEY_CARD_TYPE to CARD_B_TYPE,
                    KEY_DISPLAY to CARD_B_DISPLAY,
                ),
            ),
            ExpectedRow(
                key = FixtureKey.DASHBOARD,
                label = "Dashboard (ordered 1, inherits its collection through the join disjunction)",
                type = TYPE_DASHBOARD,
                itemId = dashboardId,
                ordering = 1,
                createdAt = dashboardCreatedAt,
                // `collection.name` and `collection.description` are dissoc'd for a
                // non-collection type (models/bookmark.clj:53-54), but
                // `collection.authority_level` and `collection.is_remote_synced` are NOT --
                // which is what makes the second arm of the disjunction observable.
                fields = mapOf(
                    KEY_NAME to "$token dashboard",
                    KEY_DESCRIPTION to DASHBOARD_DESCRIPTION,
                    KEY_AUTHORITY_LEVEL to AUTHORITY_LEVEL_OFFICIAL,
                    KEY_IS_REMOTE_SYNCED to false,
                ),
            ),
            ExpectedRow(
                key = FixtureKey.COLLECTION,
                label = "Collection (ordered 2, collection-owned projections unshadowed)",
                type = TYPE_COLLECTION,
                itemId = bookmarkedCollectionId,
                ordering = 2,
                createdAt = collectionCreatedAt,
                fields = mapOf(
                    KEY_NAME to "$token bookmarked collection",
                    KEY_DESCRIPTION to BOOKMARKED_COLLECTION_DESCRIPTION,
                    KEY_IS_REMOTE_SYNCED to true,
                ),
            ),
            ExpectedRow(
                key = FixtureKey.DOCUMENT,
                label = "Document (unordered, fourth UNION branch)",
                type = TYPE_DOCUMENT,
                itemId = documentId,
                ordering = null,
                createdAt = documentCreatedAt,
                // `document` has no `description` column at all
                // (resources/migrations/057_update_migrations.yaml), which is exactly why the
                // query projects only `document.name` and `document.archived` (:147-148).
                fields = mapOf(KEY_NAME to "$token document"),
            ),
            ExpectedRow(
                key = FixtureKey.EXPLORATION,
                label = "Exploration (unordered, fifth UNION branch)",
                type = TYPE_EXPLORATION,
                itemId = explorationId,
                ordering = null,
                createdAt = explorationCreatedAt,
                fields = mapOf(
                    KEY_NAME to "$token exploration",
                    KEY_DESCRIPTION to EXPLORATION_DESCRIPTION,
                ),
            ),
        )

        return GoldenDataset(
            token = token,
            expected = expectedOrder(rows),
            archived = mapOf(
                TYPE_CARD to archivedCardId,
                TYPE_DASHBOARD to archivedDashboardId,
                TYPE_COLLECTION to archivedCollectionId,
                TYPE_DOCUMENT to archivedDocumentId,
                TYPE_EXPLORATION to archivedExplorationId,
            ),
        )
    }

    // =============================================================================
    // Region 4 -- the expected order, and the fixture's write and delete primitives
    // =============================================================================

    /**
     * The order the DETECTED engine must produce, derived rather than hardcoded.
     *
     * `ORDER BY bookmark_ordering.ordering <direction>, created_at DESC`
     * (`src/metabase/bookmarks/models/bookmark.clj:172-177`) where `<direction>` is
     * `:asc-nulls-last` for `:postgres` and `:h2` and plain `:asc` for `:mysql`.
     *
     * **The inline comment at `:173-174` is wrong.** It reads that NULLS LAST "is default
     * behavior for MySQL anyway"; MySQL sorts NULLs FIRST under ASC. Fidelity means
     * reproducing the OBSERVABLE order -- NULLs last on PostgreSQL and H2, NULLs FIRST on
     * MySQL -- not the comment's intent, so the difference is encoded as an explicit
     * per-engine expectation and asserted rather than tolerated.
     *
     * Because three rows carry an ordering and three do not, the two engine families
     * produce two completely different sequences. That is the point: a port that got the
     * NULL position wrong could not accidentally pass.
     */
    private fun expectedOrder(rows: List<ExpectedRow>): List<ExpectedRow> {
        val ordered = rows.filter { it.ordering != null }.sortedBy { requireNotNull(it.ordering) }
        val unordered = rows.filter { it.ordering == null }.sortedByDescending { it.createdAt }
        return when (engine) {
            ENGINE_POSTGRES, ENGINE_H2 -> ordered + unordered
            ENGINE_MYSQL -> unordered + ordered
            else -> fail(
                "Unsupported application-database engine '$engine'. " +
                    "`$APP_DB_CONNECTION_NS/$APPLICATION_DB_FN` accepts only :h2, :mysql and :postgres " +
                    "(src/metabase/app_db/connection.clj:79), and the ORDER BY direction at " +
                    "models/bookmark.clj:172-177 branches on exactly those three.",
            )
        }
    }

    /**
     * Inserts one row of `modelName`, merging [overrides] over the model's
     * `with-temp-defaults`, and returns its generated id.
     *
     * Reusing `toucan2.tools.with-temp/with-temp-defaults` is what keeps this seeder short
     * and honest: it is the same attribute map `mt/with-temp` uses, so a NOT NULL column
     * the retained tests never think about -- `report_card.dataset_query`,
     * `report_card.database_id`, `document.content_type`, `exploration.entity_id` -- is
     * filled the same way here as it is there, and a future schema addition is picked up
     * without editing this file. The id is always READ BACK from the database rather than
     * predicted, which is what makes it engine-neutral.
     */
    private fun insertModelRow(modelName: String, vararg overrides: Pair<Any, Any?>): Long {
        val model = modelKeyword(modelName)
        val defaults = withTempDefaultsFn.invoke(model)
            ?: fail(
                "`$WITH_TEMP_NS/$WITH_TEMP_DEFAULTS_VAR` returned nil for :$MODEL_KEYWORD_NS/$modelName. " +
                    "Its methods are registered by `set-with-temp-defaults!` in " +
                    "test/metabase/test/util.clj:436-442, which `@BeforeAll` requires.",
            )
        val row = if (overrides.isEmpty()) defaults else mergeFn.invoke(defaults, clojureMap(*overrides))
        val inserted = insertReturningInstancesFn.invoke(model, row) as? List<*>
            ?: fail(
                "`$TOUCAN_NS/$INSERT_RETURNING_INSTANCES_VAR` returned " +
                    "${describe(insertReturningInstancesFn.invoke(model, row))} rather than a sequence of " +
                    "instances for :$MODEL_KEYWORD_NS/$modelName.",
            )
        val instance = inserted.firstOrNull()
            ?: fail("Inserting :$MODEL_KEYWORD_NS/$modelName returned an empty sequence of instances.")
        return idOf(instance, ":$MODEL_KEYWORD_NS/$modelName")
    }

    /**
     * Inserts one bookmark row for `:rasta` with an explicit `created_at`.
     *
     * Goes through the model rather than raw SQL deliberately, so the real
     * `t2/define-before-insert` on `:model/CollectionBookmark` -- which calls
     * `collection/check-allowed-content` (`models/bookmark.clj:189-191`) -- runs exactly
     * as it does in production. The fixture's collections carry no Library `:type`, so
     * the enterprise implementation permits them; had it not, the fixture would fail
     * loudly here rather than produce a quietly different dataset.
     */
    private fun insertBookmark(modelName: String, itemIdColumn: String, itemId: Long, createdAt: OffsetDateTime) {
        insertFn.invoke(
            modelKeyword(modelName),
            clojureMap(
                keyword(KEY_USER_ID) to rastaId,
                keyword(itemIdColumn) to itemId,
                keyword(KEY_CREATED_AT) to createdAt,
            ),
        )
    }

    /**
     * Inserts one `bookmark_ordering` row.
     *
     * `type` is stored as a String, matching what `save-ordering!` writes from the JSON
     * body (`models/bookmark.clj:180-187`) and what the three-way join compares against
     * the union's `(h2x/literal "card")` style type column (`:157-160`). The table is the
     * only one of the six with no `created_at` column
     * (`resources/migrations/initialization/metabase_postgres.sql:71-77`), so none is set.
     */
    private fun insertOrdering(type: String, itemId: Long, ordering: Int) {
        insertFn.invoke(
            modelKeyword(MODEL_BOOKMARK_ORDERING),
            clojureMap(
                keyword(KEY_USER_ID) to rastaId,
                keyword(KEY_TYPE) to type,
                keyword(KEY_ITEM_ID) to itemId,
                keyword(KEY_ORDERING) to ordering,
            ),
        )
    }

    /**
     * Sets one column on one row with raw Honey SQL, bypassing every model hook.
     *
     * Used for `archived` and `authority_level`, and for two distinct reasons. Archiving
     * through a model's write path drags in the trash machinery -- `archive_operation_id`,
     * `trashed_from_collection_id`, cascade to contents -- none of which this fixture
     * wants; the query reads the `archived` COLUMN (`:163-166`) and this writes that
     * column. And `authority_level` is a premium-gated concept whose model path could
     * filter the value out, while the query, again, just reads the column (`:143`).
     *
     * A Honey SQL map rather than a SQL string, so identifier quoting follows the app-db
     * dialect on all three engines. `test/metabase/test/util.clj:933-935` executes DML
     * through this same var, so the path is precedented.
     *
     * This is an UPDATE of one row. It is not DDL: no table, column, index or constraint
     * is created, altered or dropped anywhere in this file (AAP 0.2.4, AAP 0.9.2).
     */
    private fun updateColumn(table: String, column: String, value: Any?, id: Long) {
        queryOneFn.invoke(
            clojureMap(
                keyword(HONEY_UPDATE) to keyword(table),
                keyword(HONEY_SET) to clojureMap(keyword(column) to value),
                keyword(HONEY_WHERE) to clojureVector(keyword(HONEY_EQUALS), keyword(KEY_ID), id),
            ),
        )
    }

    /** Deletes one row by id with raw Honey SQL. The fallback when a model delete refuses. */
    private fun deleteRow(table: String, id: Long) {
        queryOneFn.invoke(
            clojureMap(
                keyword(HONEY_DELETE_FROM) to keyword(table),
                keyword(HONEY_WHERE) to clojureVector(keyword(HONEY_EQUALS), keyword(KEY_ID), id),
            ),
        )
    }

    /** Archives one item and verifies the flag actually landed. */
    private fun archive(modelName: String, table: String, id: Long) {
        updateColumn(table, KEY_ARCHIVED, true, id)
        val row = selectOneFn.invoke(clojureVector(modelKeyword(modelName), archivedKeyword), idKeyword, id)
        val flag = valueAt(row, archivedKeyword)
        assertTrue(
            isTruthyFlag(flag),
            "Fixture row :$MODEL_KEYWORD_NS/$modelName id=$id was not archived (archived=${describe(flag)}). " +
                "The five ANDed archived predicates at models/bookmark.clj:163-166 would then have nothing " +
                "to filter, and the absence assertions would pass without measuring anything.",
        )
    }

    /**
     * Reads a boolean column that an engine may hand back as a number.
     *
     * MySQL stores booleans as `tinyint(1)`, so a value can arrive as `1` rather than
     * `true` depending on how far up the stack it is read. Coercing here rather than
     * casting is the same defence the sibling harnesses apply to ids, and for the same
     * reason: a wrong assumption would fail on exactly one of the three engines.
     */
    private fun isTruthyFlag(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toLong() != 0L
        else -> false
    }

    /**
     * Deletes every bookmark and ordering row belonging to `:rasta`.
     *
     * Run BEFORE seeding as well as after. Before, because the expected result set is
     * exactly the fixture's six rows, so a row leaked by a crashed earlier run would turn
     * this gate red for the wrong reason -- and running the class twice in one JVM has to
     * pass, which `unique_bookmark_user_id_ordering` would otherwise prevent. After, as
     * the cleanup. Six tables, because `bookmark_ordering` is written by
     * `PUT /api/bookmark/ordering` and read by the ordering join, and leaving it behind
     * would reorder a sibling class's results.
     */
    private fun sweepBookmarkRows() {
        BOOKMARK_TABLES.forEach { table ->
            queryOneFn.invoke(
                clojureMap(
                    keyword(HONEY_DELETE_FROM) to keyword(table),
                    keyword(HONEY_WHERE) to clojureVector(keyword(HONEY_EQUALS), keyword(KEY_USER_ID), rastaId),
                ),
            )
        }
    }

    /**
     * Removes everything [seed] wrote, in foreign-key-safe order: bookmark rows, then the
     * items, then the collections that contained them.
     *
     * Each item goes through `t2/delete!` on its model first, so the model's own
     * dependent cleanup runs exactly as it does for `with-temp`; a raw delete is the
     * fallback for a model that refuses -- an archived collection being the realistic
     * case. Failures are collected rather than thrown one at a time, so the report names
     * every leaked row instead of only the first.
     */
    private fun removeCreatedRows(created: CreatedRows) {
        val failures = mutableListOf<String>()
        runCatching { sweepBookmarkRows() }
            .onFailure { failures += "bookmark rows for user $rastaId: ${it.javaClass.name}: ${it.message}" }
        deleteItems(MODEL_CARD, TABLE_CARD, created.cardIds, failures)
        deleteItems(MODEL_DASHBOARD, TABLE_DASHBOARD, created.dashboardIds, failures)
        deleteItems(MODEL_DOCUMENT, TABLE_DOCUMENT, created.documentIds, failures)
        deleteItems(MODEL_EXPLORATION, TABLE_EXPLORATION, created.explorationIds, failures)
        deleteItems(MODEL_COLLECTION, TABLE_COLLECTION, created.collectionIds, failures)
        if (failures.isNotEmpty()) {
            fail(
                "The golden dataset could not be fully removed, so rows have leaked into the shared " +
                    "application database and the sibling verification classes will see them:\n" +
                    failures.joinToString("\n") { "  - $it" },
            )
        }
    }

    /** Deletes [ids] newest-first, model path first and raw delete as the fallback. */
    private fun deleteItems(modelName: String, table: String, ids: List<Long>, failures: MutableList<String>) {
        ids.reversed().forEach { id ->
            val viaModel = runCatching { deleteFn.invoke(modelKeyword(modelName), idKeyword, id) }
            if (viaModel.isFailure) {
                runCatching { deleteRow(table, id) }.onFailure { raw ->
                    failures += ":$MODEL_KEYWORD_NS/$modelName id=$id -- model delete failed " +
                        "(${viaModel.exceptionOrNull()?.message}) and the raw delete from $table also " +
                        "failed (${raw.javaClass.name}: ${raw.message})"
                }
            }
        }
    }

    // =============================================================================
    // Region 5 -- the two sides, and the exactly three things that are canonicalized
    // =============================================================================

    /**
     * `GET /api/bookmark` as `:rasta`, through the whole composed stack.
     *
     * `mt/user-http-request` is a plain `IFn` -- `(partial user-request client/client)`
     * at `test/metabase/test/data/users.clj:225-232` -- so it is invoked directly rather
     * than through the test bridge, which exists only for MACROS. Underneath,
     * `-mock-client` calls `((server.test-handler/test-handler) request ...)`
     * (`test/metabase/test/http_client.clj:407`): session middleware, then `+auth`, then
     * the route map, then `RingEntryPoint.ringHandler("/bookmark")`. The `200` argument is
     * itself an assertion -- `check-status-code` throws on anything else -- so a 500 from
     * the module surfaces here rather than as an empty list.
     *
     * The returned body is already JSON-decoded by `parse-response`
     * (`test/metabase/test/http_client.clj:193-207`).
     */
    private fun kotlinSideResponse(): Any? =
        userHttpRequestFn.invoke(
            keyword(TEST_USER_RASTA),
            keyword(HTTP_METHOD_GET),
            HTTP_OK,
            BOOKMARK_ENDPOINT,
        )

    /**
     * The retained implementation's result, projected onto the wire exactly as the
     * retained endpoint would project it.
     *
     * The projection is not a guess: the value is encoded with `metabase.util.json/encode`
     * -- the host's OWN encoder, which is what serialized the retained endpoint's
     * responses -- and decoded straight back with `metabase.util.json/decode+kw`. That
     * settles the two representation differences the in-process value would otherwise
     * carry against an HTTP response, and settles them by construction rather than by
     * assumption:
     *
     *  - `card_type` is a Clojure KEYWORD in the result (`models/bookmark.clj:66`) and a
     *    string on the wire. `test/metabase/bookmarks/api_test.clj:83` asserts
     *    `(= "question" (:card_type ...))` against the retained endpoint, which confirms
     *    the encoder's rendering independently.
     *  - integer widths differ between a JDBC read and a JSON parse.
     *
     * The two DECODERS are provably equivalent for this payload, which is why comparing a
     * `decode+kw` result against a `parse-response` result is sound.
     * `parse-response` differs from `decode+kw` in exactly two ways -- it parses a key
     * that reads as a number into a number (`parse-response-key`, `:182-191`) and it
     * coerces the values of nine date-named keys (`:146-180`) -- and
     * [onlyEmitsLowercaseSnakeCaseKeysWithinTheClosedResultSchema] plus
     * [omitsCreatedAtFromEveryRow] establish that neither applies here.
     */
    private fun referenceSideResponse(): Any? {
        val native = bookmarksForUserFn.invoke(rastaId)
        val wire = jsonEncodeFn.invoke(native) as? String
            ?: fail("`$JSON_NS/$JSON_ENCODE_VAR` did not return a String for the reference result.")
        return jsonDecodeKwFn.invoke(wire)
    }

    /** The raw JSON the reference result projects to, for the informational artifact. */
    private fun referenceSideJson(): String =
        jsonEncodeFn.invoke(bookmarksForUserFn.invoke(rastaId)) as? String
            ?: fail("`$JSON_NS/$JSON_ENCODE_VAR` did not return a String for the reference result.")

    /**
     * Rows in canonical form, ready to compare.
     *
     * Exactly three things are canonicalized, and nothing else:
     *
     *  1. **Key form.** Clojure keyword keys and JSON string keys are folded to one
     *     string form.
     *  2. **Key case, and a qualifier if one ever appears.** H2 application databases
     *     uppercase identifiers -- stated authoritatively in `quoting-style`'s docstring
     *     (`src/metabase/app_db/connection.clj:101-104`) and visible throughout
     *     `resources/migrations/initialization/metabase_h2.sql:644-648` -- so a result-set
     *     label could reach a key in a different case on one engine than another. Folding
     *     here means such a difference cannot masquerade as a mismatch; it does not HIDE
     *     one, because
     *     [onlyEmitsLowercaseSnakeCaseKeysWithinTheClosedResultSchema] asserts the RAW,
     *     unfolded keys of both sides are already lowercase and unqualified.
     *  3. **Timestamps**, to one instant. No timestamp survives
     *     `normalize-bookmark-result`'s `select-keys` (`:68-69`), so this branch should
     *     never fire -- it exists so that a timestamp appearing on one side, in a
     *     different lexical rendering per engine (`now()` on PostgreSQL,
     *     `CURRENT_TIMESTAMP(6)` naive on MySQL, `LOCALTIMESTAMP` on H2, AAP 0.4.2), could
     *     not be mistaken for either a match or a mismatch.
     *
     * A missing key, a renamed key, an added key or a changed JSON type is NOT
     * canonicalized away -- those are precisely the failures this gate exists to catch --
     * and an unrecognised value type fails loudly rather than being coerced into
     * agreement.
     */
    private fun canonicalRows(raw: Any?, side: String): List<Map<String, Any?>> {
        val rows = raw as? List<*>
            ?: fail("The $side result is ${describe(raw)} rather than a sequence of bookmark rows.")
        return rows.mapIndexed { index, row -> canonicalRow(row, "$side row $index") }
    }

    /** One row in canonical form. */
    private fun canonicalRow(raw: Any?, what: String): Map<String, Any?> {
        val row = raw as? Map<*, *>
            ?: fail("$what is ${describe(raw)} rather than a map.")
        val canonical = LinkedHashMap<String, Any?>()
        row.forEach { (key, value) ->
            val name = canonicalKey(key, what)
            // Two distinct raw keys folding to one canonical key would silently discard a
            // field, so the collision is a failure rather than a last-writer-wins.
            if (canonical.containsKey(name)) {
                fail(
                    "$what has two distinct keys that both canonicalize to '$name', so the fold would " +
                        "discard one of them. Raw keys: ${row.keys}",
                )
            }
            canonical[name] = canonicalValue(value, "$what key '$name'")
        }
        return canonical
    }

    /** A key's canonical form: unqualified, lowercase, as a String. */
    private fun canonicalKey(key: Any?, what: String): String {
        val name = when (key) {
            is Keyword -> key.name
            is String -> key
            else -> fail("$what has key ${describe(key)}, which is neither a keyword nor a string.")
        }
        return name.substringAfterLast('.').lowercase()
    }

    /** A value's canonical form. Unrecognised types fail rather than being coerced. */
    private fun canonicalValue(value: Any?, what: String): Any? = when (value) {
        null -> null
        is Boolean -> value
        is String -> value
        is Double, is Float, is java.math.BigDecimal -> (value as Number).toDouble()
        is Number -> value.toLong()
        is Keyword -> value.name
        is Instant -> value
        is OffsetDateTime -> value.toInstant()
        is ZonedDateTime -> value.toInstant()
        is LocalDateTime -> value.toInstant(ZoneOffset.UTC)
        is java.util.Date -> value.toInstant()
        else -> fail(
            "$what holds ${describe(value)}, which is not a JSON scalar this comparison knows how to " +
                "canonicalize. Coercing it would manufacture agreement, so it is reported instead.",
        )
    }

    /** The RAW, unfolded key names of every row, for the key-shape assertions. */
    private fun rawKeyNames(raw: Any?, side: String): List<List<String>> {
        val rows = raw as? List<*>
            ?: fail("The $side result is ${describe(raw)} rather than a sequence of bookmark rows.")
        return rows.mapIndexed { index, row ->
            val map = row as? Map<*, *> ?: fail("$side row $index is ${describe(row)} rather than a map.")
            map.keys.map { key ->
                when (key) {
                    is Keyword -> key.name
                    is String -> key
                    else -> fail("$side row $index has key ${describe(key)}.")
                }
            }
        }
    }

    /** `"<type>-<item_id>"` per row, the compound identity the frontend loads entities by. */
    private fun rowIdentities(rows: List<Map<String, Any?>>): List<String> =
        rows.map { row ->
            row[KEY_ID] as? String
                ?: fail("A row's `$KEY_ID` is ${describe(row[KEY_ID])} rather than a string: $row")
        }

    /** The canonical rows of one bookmark type, in result order. */
    private fun rowsOfType(rows: List<Map<String, Any?>>, type: String): List<Map<String, Any?>> =
        rows.filter { it[KEY_TYPE] == type }

    /** The one canonical row for an expected fixture row, or a failure naming what is missing. */
    private fun rowFor(rows: List<Map<String, Any?>>, expected: ExpectedRow, side: String): Map<String, Any?> {
        val matches = rows.filter { it[KEY_TYPE] == expected.type && it[KEY_ITEM_ID] == expected.itemId }
        return when (matches.size) {
            1 -> matches.single()
            0 -> fail(
                "The $side result has no row for ${expected.label} " +
                    "(type=${expected.type}, item_id=${expected.itemId}). Rows present: " +
                    "${rowIdentities(rows)}",
            )
            else -> fail(
                "The $side result has ${matches.size} rows for ${expected.label} " +
                    "(type=${expected.type}, item_id=${expected.itemId}); the union should produce exactly " +
                    "one. A duplicated row is the signature of a join that matched more rows than it " +
                    "should -- the `collection.id IN (...)` disjunction at models/bookmark.clj:155-156 or " +
                    "the three-way ordering join at :157-160 are the two candidates.",
            )
        }
    }

    // =============================================================================
    // Region 6 -- the informational SQL capture
    // =============================================================================
    //
    // AAP 0.7.1: "Both SQL strings are captured into the test artifact for human
    // side-by-side review, but the assertion is on results." So this region produces a
    // file and NOTHING here can fail a test. Every step is wrapped, and a capture that
    // does not work records why in the artifact and returns.
    //
    // Both sides are captured with ONE instrument, which is the only reason it is worth
    // building: the retained implementation and the shaded Kotlin module both acquire
    // their connections from the earmuffed `application-db` var in `metabase.app-db.connection`
    // through `metabase.compat.AppDbDataSource`, which resolves that var on every
    // acquisition -- so an application database whose `:data-source` records the SQL it is
    // handed sees both. `clojure.core/assoc` on the record preserves its `:db-type`,
    // `:status`, `:id` and `:lock`, so nothing about the host changes except which object
    // the connections come from. And Clojure's `future` conveys dynamic bindings, so the
    // binding still applies inside `client-full-response`'s
    // `@(future (-mock-client parsed))` (`test/metabase/test/http_client.clj:480`).

    /** What the capture found, plus why it found nothing when it did not. */
    private class CapturedSql(
        val referenceStatements: List<String>,
        val kotlinStatements: List<String>,
        val notes: List<String>,
    )

    /** Records the SQL of every statement prepared on a connection it hands out. */
    private class RecordingDataSource(
        private val delegate: DataSource,
        private val recorded: MutableList<String>,
    ) : DataSource {
        override fun getConnection(): Connection = recording(delegate.connection)

        override fun getConnection(username: String?, password: String?): Connection =
            recording(delegate.getConnection(username, password))

        private fun recording(connection: Connection): Connection =
            Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf<Class<*>>(Connection::class.java),
                StatementRecorder(connection, recorded),
            ) as Connection

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> unwrap(iface: Class<T>): T =
            if (iface.isInstance(this)) this as T else delegate.unwrap(iface)

        override fun isWrapperFor(iface: Class<*>): Boolean =
            iface.isInstance(this) || delegate.isWrapperFor(iface)

        override fun getLogWriter(): PrintWriter? = delegate.logWriter

        override fun setLogWriter(out: PrintWriter?) {
            delegate.logWriter = out
        }

        override fun getLoginTimeout(): Int = delegate.loginTimeout

        override fun setLoginTimeout(seconds: Int) {
            delegate.loginTimeout = seconds
        }

        override fun getParentLogger(): Logger = Logger.getLogger(RecordingDataSource::class.java.name)
    }

    /**
     * Records the SQL passed to a connection's statement factories and delegates
     * everything else untouched.
     *
     * A dynamic proxy rather than a hand-written `Connection` implementation: the
     * interface has well over a hundred methods, and every one this class does not care
     * about must behave exactly as the pooled connection does -- including `close()`,
     * which has to return the connection to the pool. Delegating by reflection makes that
     * true by construction instead of by exhaustive transcription.
     */
    private class StatementRecorder(
        private val delegate: Connection,
        private val recorded: MutableList<String>,
    ) : java.lang.reflect.InvocationHandler {
        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            if (method.name in SQL_BEARING_METHODS) {
                (args?.firstOrNull() as? String)?.let(recorded::add)
            }
            return try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (invocation: InvocationTargetException) {
                // Unwrap, so a SQLException from the real connection reaches the caller as
                // itself rather than as a reflection wrapper it cannot handle.
                throw invocation.targetException
            }
        }
    }

    /** Runs both sides once more against a recording application database. Never throws. */
    @Suppress("ReturnCount")
    private fun captureSql(): CapturedSql {
        val notes = mutableListOf<String>()
        val recorded: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val applicationDb = runCatching { ClojureRuntime.deref(APP_DB_CONNECTION_NS, APPLICATION_DB_DYNAMIC_VAR) }
            .getOrElse { failure ->
                notes += "Could not read $APP_DB_CONNECTION_NS/$APPLICATION_DB_DYNAMIC_VAR: ${failure.message}"
                return CapturedSql(emptyList(), emptyList(), notes)
            }
        val pool = valueAt(applicationDb, dataSourceKeyword) as? DataSource
        if (pool == null) {
            notes += "The application database's `:data-source` is not a javax.sql.DataSource; nothing to wrap."
            return CapturedSql(emptyList(), emptyList(), notes)
        }
        val recordingDb = runCatching {
            assocFn.invoke(applicationDb, dataSourceKeyword, RecordingDataSource(pool, recorded))
        }.getOrElse { failure ->
            notes += "Could not build a recording application database: ${failure.message}"
            return CapturedSql(emptyList(), emptyList(), notes)
        }
        val reference =
            captureOneSide(recordingDb, recorded, notes, SIDE_REFERENCE) { bookmarksForUserFn.invoke(rastaId) }
        val kotlin = captureOneSide(recordingDb, recorded, notes, SIDE_KOTLIN) { kotlinSideResponse() }
        return CapturedSql(reference, kotlin, notes)
    }

    /** One capture pass: bind the recording database, run [body], keep the bookmark statements. */
    private fun captureOneSide(
        recordingDb: Any?,
        recorded: MutableList<String>,
        notes: MutableList<String>,
        side: String,
        body: () -> Any?,
    ): List<String> {
        synchronized(recorded) { recorded.clear() }
        runCatching { doWithApplicationDbFn.invoke(recordingDb, Thunk(body)) }
            .onFailure { notes += "The $side capture pass failed: ${it.javaClass.name}: ${it.message}" }
        val snapshot = synchronized(recorded) { recorded.toList() }
        return snapshot.filter(::mentionsABookmarkTable).distinct()
    }

    /** True when a statement names one of the six bookmark tables. Keeps settings-cache noise out. */
    private fun mentionsABookmarkTable(sql: String): Boolean {
        val lowered = sql.lowercase()
        return BOOKMARK_TABLES.any(lowered::contains)
    }

    /**
     * Writes the informational artifact: both sides' SQL and canonical rows, the
     * reference side's wire JSON, and the fixture that produced them.
     *
     * The rows are written in their CANONICAL form rather than as the raw decoded values,
     * for a concrete reason: `parse-response` ends in
     * `(map auto-deserialize-dates response)` (`test/metabase/test/http_client.clj:154`),
     * so the HTTP body is a `clojure.lang.LazySeq` whose `toString` does not realize its
     * elements and renders as `clojure.lang.LazySeq@98e50f80` -- useless to a reviewer.
     *
     * Labelled INFORMATIONAL ONLY in the file itself and on standard output, because a
     * reader who mistook it for the gate would draw exactly the wrong conclusion -- AAP
     * 0.7.1 is explicit that byte-identical SQL text is not achievable across two
     * independent generators and that a gate on text "would fail on whitespace before it
     * tested behaviour".
     */
    private fun writeCapturedArtifacts(comparison: Comparison) {
        val dataset = comparison.dataset
        runCatching {
            val captured = captureSql()
            val report = buildString {
                appendLine("# /api/bookmark union-query capture -- INFORMATIONAL ONLY, NOTHING ASSERTS ON THIS FILE")
                appendLine("#")
                appendLine("# AAP 0.7.1: two independent SQL generators (HoneySQL 2.7.1350 and Exposed 1.3.0) will")
                appendLine("# not emit identical text, so the gate is semantic identity of the RESULTS. This capture")
                appendLine("# exists for human side-by-side review of the two statements and for nothing else.")
                appendLine()
                appendLine("engine            : $engine")
                appendLine("fixture token     : ${dataset.token}")
                appendLine("acting user       : :$TEST_USER_RASTA (id $rastaId)")
                appendLine("expected order    : ${dataset.expectedIdentities}")
                appendLine("archived item ids : ${dataset.archived}")
                appendLine()
                appendLine("## Retained Clojure -- $BOOKMARK_MODEL_NS/$BOOKMARKS_FOR_USER_VAR")
                appendLine("### statements (${captured.referenceStatements.size})")
                captured.referenceStatements.forEach { appendLine("    $it") }
                appendLine("### wire projection")
                appendLine("    ${runCatching { referenceSideJson() }.getOrElse { "unavailable: ${it.message}" }}")
                appendLine("### canonical rows")
                comparison.referenceRows.forEach { appendLine("    $it") }
                appendLine()
                appendLine("## Kotlin module -- GET /api/bookmark through RingEntryPoint")
                appendLine("### statements (${captured.kotlinStatements.size})")
                captured.kotlinStatements.forEach { appendLine("    $it") }
                appendLine("### canonical rows")
                comparison.kotlinRows.forEach { appendLine("    $it") }
                if (captured.notes.isNotEmpty()) {
                    appendLine()
                    appendLine("## Capture notes (the capture is best-effort and cannot fail this class)")
                    captured.notes.forEach { appendLine("    $it") }
                }
            }
            val target = File(artifactsDirectory, "$SQL_ARTIFACT_PREFIX-$engine.txt")
            target.writeText(report)
            println("BookmarksUnionQueryTest: informational SQL capture written to ${target.absolutePath}")
            println("BookmarksUnionQueryTest: that capture is informational only; the gate is on results.")
        }.onFailure {
            println(
                "BookmarksUnionQueryTest: the informational SQL capture could not be written " +
                    "(${it.javaClass.name}: ${it.message}). This does not affect any assertion.",
            )
        }
    }

    // =============================================================================
    // Region 7 -- the ported assertion, and the route guard as a reported test
    // =============================================================================

    /**
     * `test/metabase/bookmarks/models/bookmark_test.clj:7-9`, ported.
     *
     * ```clojure
     * (deftest ^:parallel bookmarks-for-user-test
     *   (testing "Sanity check: just make sure the bookmarks-for-user DB query actually works"
     *     (is (some? (bookmark/bookmarks-for-user (mt/user->id :rasta))))))
     * ```
     *
     * This is the method `backend/bookmarks/PARITY.md` row 35 names, and it carries the
     * retained assertion's substance and nothing more: the five-branch union query
     * executes end to end for `:rasta` and returns a non-nil result. It runs against
     * whatever bookmarks that user happens to have, exactly as the retained deftest does,
     * so it is independent of the golden dataset -- and it therefore also stands as
     * evidence the query runs against an EMPTY set, which the fixtured comparison cannot
     * show.
     *
     * The return type is checked as well as its nil-ness. The retained function is typed
     * `:- [:sequential BookmarkResult]` (`models/bookmark.clj:127`), so a non-sequential
     * return would be a contract break that `some?` alone would wave through, and AAP
     * 0.10.2 requires each ported assertion be "executable, not merely mapped".
     * Everything beyond this method is new coverage rather than a ported assertion, which
     * `PARITY.md` §8 states explicitly.
     */
    @Test
    @DisplayName("bookmarks-for-user runs end to end for :rasta and returns a sequential result (PARITY row 35)")
    fun unionQueryReturnsRowsForUser() {
        val result = bookmarksForUserFn.invoke(rastaId)
        assertNotNull(
            result,
            "`$BOOKMARK_MODEL_NS/$BOOKMARKS_FOR_USER_VAR` returned nil for :$TEST_USER_RASTA (id $rastaId). " +
                "The five-branch union query at models/bookmark.clj:72-178 did not execute.",
        )
        assertTrue(
            result is List<*>,
            "`$BOOKMARK_MODEL_NS/$BOOKMARKS_FOR_USER_VAR` returned ${describe(result)}, but it is typed " +
                "`:- [:sequential BookmarkResult]` (models/bookmark.clj:127).",
        )
    }

    /**
     * The non-vacuity guard, reported as a test of its own and not only as a precondition.
     *
     * `@BeforeAll` already runs this, but a precondition that fails inside a lifecycle
     * method is reported as an initialization error rather than as the specific,
     * actionable fact that the run was pointed at the wrong implementation. Reporting it
     * as a test makes the reason legible in the JUnit XML.
     */
    @Test
    @DisplayName("/api/bookmark is served by the shaded Kotlin module, so the comparison is not self-equal")
    fun theRouteUnderTestIsTheKotlinModule() {
        assertTheRouteIsServedByTheKotlinModule()
    }

    // =============================================================================
    // Region 8 -- the golden-dataset comparison
    // =============================================================================

    /** Both sides' rows over one seeded fixture, captured before cleanup and never mutated. */
    private class Comparison(
        val dataset: GoldenDataset,
        val kotlinRows: List<Map<String, Any?>>,
        val referenceRows: List<Map<String, Any?>>,
        val kotlinRawKeys: List<List<String>>,
        val referenceRawKeys: List<List<String>>,
    )

    /**
     * Seeds the golden dataset once, snapshots both sides, cleans up, and then reports.
     *
     * The whole fixture lifecycle happens INSIDE the factory and the assertions run over
     * immutable snapshots afterwards. Three properties follow, and each of them is why the
     * shape is this way rather than a `@Test` per case or a `@BeforeEach` fixture:
     *
     *  - The database is seeded exactly once, so the ~fifteen inserts and the two full
     *    query executions are not repeated per assertion.
     *  - Cleanup is complete before the first assertion is evaluated, so a failing
     *    assertion cannot leave rows behind for the sibling classes -- and running this
     *    class twice in one JVM passes, which `unique_bookmark_user_id_ordering` would
     *    otherwise forbid.
     *  - Each case is reported individually, so a failure names the clause it belongs to
     *    instead of stopping at the first `assertEquals` of a six-row list.
     */
    @TestFactory
    @DisplayName("The golden dataset: result-level SQL identity, clause by clause")
    fun goldenDatasetPreservesTheUnionQuerySemantics(): List<DynamicNode> {
        val comparison = withGoldenDataset { dataset ->
            val kotlinRaw = kotlinSideResponse()
            val referenceRaw = referenceSideResponse()
            // Snapshot both sides BEFORE the capture pass, which re-runs them against a
            // wrapped application database. The comparison must measure the ordinary path.
            val snapshot = Comparison(
                dataset = dataset,
                kotlinRows = canonicalRows(kotlinRaw, SIDE_KOTLIN),
                referenceRows = canonicalRows(referenceRaw, SIDE_REFERENCE),
                kotlinRawKeys = rawKeyNames(kotlinRaw, SIDE_KOTLIN),
                referenceRawKeys = rawKeyNames(referenceRaw, SIDE_REFERENCE),
            )
            writeCapturedArtifacts(snapshot)
            snapshot
        }
        return listOf(
            matchesTheRetainedImplementationExactly(comparison),
            matchesTheExplicitlyExpectedPayload(comparison),
            returnsOneRowPerActiveBookmark(comparison),
            preservesRowOrderForThisEngine(comparison),
            buildsTheCompoundIdFromTypeAndItemId(comparison),
            excludesArchivedItemsOfEveryType(comparison),
            keepsRowsWhoseCollectionJoinMisses(comparison),
            cardBookmarksDoNotInheritTheirCollection(comparison),
            dashboardBookmarksInheritTheirDashboardsCollection(comparison),
            collectionBookmarksCarryTheirOwnProjections(comparison),
            projectsTheDocumentAndExplorationBranches(comparison),
            dropsProjectionsThatDoNotBelongToTheBookmarkedType(comparison),
            keywordizesTheCardTypeProjection(comparison),
            onlyEmitsLowercaseSnakeCaseKeysWithinTheClosedResultSchema(comparison),
            omitsCreatedAtFromEveryRow(comparison),
        )
    }

    /**
     * The AAP 0.7.1 gate itself: identical rows, identical column set, identical order.
     *
     * One equality over two lists of maps, which covers row count, key presence and
     * absence, every value and the order all at once. The narrower cases that follow exist
     * for diagnosis, not for coverage -- this is the assertion the gate is.
     */
    private fun matchesTheRetainedImplementationExactly(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Kotlin GET /api/bookmark equals the retained bookmarks-for-user result") {
            assertEquals(
                comparison.referenceRows,
                comparison.kotlinRows,
                "The Kotlin module's rows differ from the retained implementation's over the same seeded " +
                    "database on $engine. AAP 0.7.1 requires identical rows, columns and order; the " +
                    "informational SQL capture in $artifactsDirectory shows both statements.",
            )
        }

    /**
     * And both sides match what the fixture was BUILT to produce.
     *
     * Two implementations agreeing is necessary and not sufficient: they could agree on
     * something wrong, and a fixture that silently failed to write a row would make them
     * agree on a shorter list. Asserting the explicit payload as well is what makes the
     * previous case impossible to satisfy vacuously.
     */
    private fun matchesTheExplicitlyExpectedPayload(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Both sides match the payload the golden dataset was built to produce") {
            assertEquals(
                comparison.dataset.expectedPayloads,
                comparison.referenceRows,
                "The retained implementation does not produce the payload this fixture was built for on " +
                    "$engine, so the comparison against Kotlin would be measuring something other than " +
                    "the golden dataset.",
            )
            assertEquals(
                comparison.dataset.expectedPayloads,
                comparison.kotlinRows,
                "The Kotlin module does not produce the payload this fixture was built for on $engine.",
            )
        }

    /** Six active bookmarks in, six rows out -- and never eleven, which archiving must prevent. */
    private fun returnsOneRowPerActiveBookmark(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Exactly ${ACTIVE_BOOKMARK_COUNT} rows: one per active bookmark, no duplication") {
            assertEquals(
                ACTIVE_BOOKMARK_COUNT,
                comparison.referenceRows.size,
                "The retained implementation returned ${comparison.referenceRows.size} rows " +
                    "(${rowIdentities(comparison.referenceRows)}) for a fixture of $ACTIVE_BOOKMARK_COUNT " +
                    "active and ${comparison.dataset.archived.size} archived bookmarks.",
            )
            assertEquals(
                ACTIVE_BOOKMARK_COUNT,
                comparison.kotlinRows.size,
                "The Kotlin module returned ${comparison.kotlinRows.size} rows " +
                    "(${rowIdentities(comparison.kotlinRows)}).",
            )
        }

    /**
     * Row order, per engine, with the NULL position asserted rather than tolerated.
     *
     * The expected sequence is derived from the detected engine in [expectedOrder]:
     * ordered rows first on PostgreSQL and H2 (`:asc-nulls-last`), unordered rows first on
     * MySQL (plain `:asc`, which puts NULLs FIRST -- the inline comment at
     * `models/bookmark.clj:173-174` says otherwise and is wrong). Because three rows carry
     * an ordering and three do not, the two sequences share no common prefix, so an
     * implementation that got the NULL position wrong cannot pass this by luck.
     */
    private fun preservesRowOrderForThisEngine(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Row order matches the $engine expectation, NULL ordering position included") {
            assertEquals(
                comparison.dataset.expectedIdentities,
                rowIdentities(comparison.referenceRows),
                "The retained implementation's row order is not the one expected for $engine. ORDER BY is " +
                    "`bookmark_ordering.ordering` then `created_at DESC` (models/bookmark.clj:172-177), " +
                    "with NULLS LAST on PostgreSQL and H2 and NULLs FIRST on MySQL. If THIS is the " +
                    "assertion that fails, the empirical result is the authority and the discrepancy must " +
                    "be reported rather than the expectation adjusted to whatever passed.",
            )
            assertEquals(
                comparison.dataset.expectedIdentities,
                rowIdentities(comparison.kotlinRows),
                "The Kotlin module's row order is not the one expected for $engine.",
            )
        }

    /**
     * `id` is `"<type>-<item_id>"` on every row.
     *
     * Built by `(str (:type ...) "-" (:item_id ...))` (`models/bookmark.clj:64`) and read
     * by the frontend's entity-loading system, so the format is contract rather than
     * cosmetic. Asserted per row on both sides, derived from that row's own `type` and
     * `item_id` rather than from the fixture, so it holds independently of which ids the
     * database happened to generate.
     */
    private fun buildsTheCompoundIdFromTypeAndItemId(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Every row's id is \"<type>-<item_id>\", derived from that same row") {
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    rows.forEach { row ->
                        assertEquals(
                            "${row[KEY_TYPE]}-${row[KEY_ITEM_ID]}",
                            row[KEY_ID],
                            "A $side row's compound `$KEY_ID` does not match its own `$KEY_TYPE` and " +
                                "`$KEY_ITEM_ID` (models/bookmark.clj:64): $row",
                        )
                    }
                }
        }

    /**
     * The five ANDed archived predicates, one assertion per type.
     *
     * `(archived = false OR archived IS NULL)` for card, dashboard, collection, document
     * and exploration (`models/bookmark.clj:163-166`). One archived item of each type is
     * bookmarked, so each predicate has something to exclude, and the exclusion is
     * asserted by item id per type rather than inferred from the row count -- a row count
     * would tell you five rows went missing without telling you which predicate did it.
     */
    private fun excludesArchivedItemsOfEveryType(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Archived items of all five types are excluded, one predicate each") {
            comparison.dataset.archived.forEach { (type, archivedId) ->
                listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                    .forEach { (side, rows) ->
                        val leaked = rows.filter { it[KEY_TYPE] == type && it[KEY_ITEM_ID] == archivedId }
                        assertTrue(
                            leaked.isEmpty(),
                            "The $side result contains the ARCHIVED $type (item_id=$archivedId): $leaked. " +
                                "The `$type.archived` arm of the WHERE clause at " +
                                "models/bookmark.clj:163-166 did not exclude it.",
                        )
                    }
            }
        }

    /**
     * The `OR archived IS NULL` arm, which is load-bearing for every single row.
     *
     * The WHERE clause ANDs five predicates, one per item table, but each row joins at
     * most one of those tables -- so on every row at least four of the five `archived`
     * columns are NULL. A port that emitted a bare `archived = false` would return an
     * EMPTY list, and Card B is the sharpest case: no collection, no ordering row, so its
     * collection join misses entirely.
     *
     * Asserting the four rows whose collection join cannot match (both cards, the document
     * and the exploration) are present is the direct observation of that arm.
     */
    private fun keepsRowsWhoseCollectionJoinMisses(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Rows whose LEFT JOINs miss survive the `OR archived IS NULL` arm") {
            listOf(FixtureKey.CARD_A, FixtureKey.CARD_B, FixtureKey.DOCUMENT, FixtureKey.EXPLORATION)
                .forEach { key ->
                    val expected = comparison.dataset.row(key)
                    // rowFor fails with the full row list when the row is missing, which is the
                    // failure a bare `archived = false` would produce.
                    rowFor(comparison.referenceRows, expected, SIDE_REFERENCE)
                    rowFor(comparison.kotlinRows, expected, SIDE_KOTLIN)
                }
        }

    /**
     * A card bookmark carries no collection projection, even when its card is in one.
     *
     * `[:in :collection.id [(h2x/identifier :field :bookmark :collection_id)
     * (h2x/identifier :field :dashboard :collection_id)]]`
     * (`models/bookmark.clj:155-156`) has two arms and neither reaches a CARD's
     * collection: the union's card branch pads `collection_id` with NULL (`:77`), and the
     * dashboard join has not matched. Card A sits inside the official collection precisely
     * so this can be observed -- a port that widened that `IN` list to include
     * `card.collection_id` would give this row an `authority_level`, and this is the case
     * that catches it.
     */
    private fun cardBookmarksDoNotInheritTheirCollection(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Card bookmarks carry no authority_level or is_remote_synced, by join design") {
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    rowsOfType(rows, TYPE_CARD).forEach { row ->
                        assertTrue(
                            !row.containsKey(KEY_AUTHORITY_LEVEL) && !row.containsKey(KEY_IS_REMOTE_SYNCED),
                            "A $side CARD row carries a collection projection: $row. Card A is inside a " +
                                "collection whose authority_level is " +
                                "'$AUTHORITY_LEVEL_OFFICIAL', but neither arm of the disjunction at " +
                                "models/bookmark.clj:155-156 reaches a card's collection, so both keys " +
                                "must be absent.",
                        )
                    }
                }
        }

    /**
     * A dashboard bookmark DOES inherit its dashboard's collection -- the second arm.
     *
     * `dashboard.collection_id` is reachable once the dashboard join has matched (`:153`),
     * so the disjunction resolves the dashboard's collection. `normalize-bookmark-result`
     * then dissocs `collection.name` and `collection.description` for a non-collection
     * type but deliberately leaves `collection.authority_level` and
     * `collection.is_remote_synced` in place (`:50-62`), which is exactly what makes the
     * arm observable: `authority_level` must be `"$AUTHORITY_LEVEL_OFFICIAL"` while `name`
     * and `description` must be the DASHBOARD's, not the collection's.
     *
     * This is the clause AAP 0.7.1 calls "the clause most likely to be mis-ported".
     */
    private fun dashboardBookmarksInheritTheirDashboardsCollection(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Dashboard bookmarks resolve their collection through the join disjunction") {
            val expected = comparison.dataset.row(FixtureKey.DASHBOARD)
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    val row = rowFor(rows, expected, side)
                    assertEquals(
                        AUTHORITY_LEVEL_OFFICIAL,
                        row[KEY_AUTHORITY_LEVEL],
                        "The $side dashboard row did not inherit its collection's authority_level, so the " +
                            "`dashboard.collection_id` arm of models/bookmark.clj:155-156 is not " +
                            "resolving: $row",
                    )
                    assertEquals(
                        false,
                        row[KEY_IS_REMOTE_SYNCED],
                        "The $side dashboard row's is_remote_synced is not the inherited `false`: $row",
                    )
                    assertEquals(
                        expected.payload[KEY_NAME],
                        row[KEY_NAME],
                        "The $side dashboard row's name is not the DASHBOARD's; the collection's name " +
                            "must be dissoc'd for a non-collection type (models/bookmark.clj:54): $row",
                    )
                    assertEquals(
                        DASHBOARD_DESCRIPTION,
                        row[KEY_DESCRIPTION],
                        "The $side dashboard row's description is not the DASHBOARD's. Its collection " +
                            "carries '$OFFICIAL_COLLECTION_DESCRIPTION', which must be dissoc'd " +
                            "(models/bookmark.clj:54) rather than shadow it: $row",
                    )
                }
        }

    /** A collection bookmark keeps its own projections, unshadowed -- the first arm. */
    private fun collectionBookmarksCarryTheirOwnProjections(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Collection bookmarks keep their own name, description and is_remote_synced") {
            val expected = comparison.dataset.row(FixtureKey.COLLECTION)
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    val row = rowFor(rows, expected, side)
                    assertEquals(expected.payload[KEY_NAME], row[KEY_NAME], "$side collection row name: $row")
                    assertEquals(
                        BOOKMARKED_COLLECTION_DESCRIPTION,
                        row[KEY_DESCRIPTION],
                        "The $side collection row's own description must survive: for type " +
                            "\"$TYPE_COLLECTION\" nothing is dissoc'd (models/bookmark.clj:53-54): $row",
                    )
                    assertEquals(
                        true,
                        row[KEY_IS_REMOTE_SYNCED],
                        "The $side collection row's is_remote_synced must be the collection's own `true`; " +
                            "the column is nullable with default false " +
                            "(resources/migrations/058_update_migrations.yaml): $row",
                    )
                    assertTrue(
                        !row.containsKey(KEY_AUTHORITY_LEVEL),
                        "The $side collection row's authority_level is NULL and must therefore be dropped " +
                            "by `remove (comp nil? second)` (models/bookmark.clj:50): $row",
                    )
                }
        }

    /** The fourth and fifth UNION branches and their own projections. */
    private fun projectsTheDocumentAndExplorationBranches(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("The document and exploration UNION branches project their own columns") {
            val document = comparison.dataset.row(FixtureKey.DOCUMENT)
            val exploration = comparison.dataset.row(FixtureKey.EXPLORATION)
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    val documentRow = rowFor(rows, document, side)
                    assertEquals(
                        document.payload[KEY_NAME],
                        documentRow[KEY_NAME],
                        "$side document row name (models/bookmark.clj:147): $documentRow",
                    )
                    assertTrue(
                        !documentRow.containsKey(KEY_DESCRIPTION),
                        "The $side document row has a `$KEY_DESCRIPTION`, but the `document` table has no " +
                            "description column (resources/migrations/057_update_migrations.yaml) and the " +
                            "query projects only `document.name` and `document.archived` " +
                            "(models/bookmark.clj:147-148): $documentRow",
                    )
                    val explorationRow = rowFor(rows, exploration, side)
                    assertEquals(
                        exploration.payload[KEY_NAME],
                        explorationRow[KEY_NAME],
                        "$side exploration row name (models/bookmark.clj:149): $explorationRow",
                    )
                    assertEquals(
                        EXPLORATION_DESCRIPTION,
                        explorationRow[KEY_DESCRIPTION],
                        "$side exploration row description (models/bookmark.clj:150): $explorationRow",
                    )
                }
        }

    /**
     * Nil-dropping: a projection belonging to another branch must be absent, not null.
     *
     * `normalize-bookmark-result` opens with `(remove (comp nil? second) result)`
     * (`models/bookmark.clj:50`) and the DTO reproduces it with `JsonInclude.NON_NULL`, so
     * the key is ABSENT rather than present-and-null -- a distinction the frontend's
     * `contains?`-style checks depend on, and one that
     * `test/metabase/bookmarks/api_test.clj:29-31` asserts directly for the card case.
     *
     * `display` and `card_type` are the sharpest probes: `report_card.display` and
     * `report_card.type` are both NOT NULL in the schema, so those columns are never null
     * for a card -- and therefore always null for everything else, because the whole
     * `report_card.*` projection misses. This is where the nil-dropping of `display` and
     * `card_type` is observed, the brief's "Card B with display and type null" being
     * unbuildable against a NOT NULL column.
     */
    private fun dropsProjectionsThatDoNotBelongToTheBookmarkedType(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Projections of other branches are absent, not null") {
            listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                .forEach { (side, rows) ->
                    rows.filter { it[KEY_TYPE] != TYPE_CARD }.forEach { row ->
                        assertTrue(
                            !row.containsKey(KEY_DISPLAY) && !row.containsKey(KEY_CARD_TYPE),
                            "A non-card $side row carries `$KEY_DISPLAY` or `$KEY_CARD_TYPE`, which come " +
                                "from `report_card` and must be dropped as nil " +
                                "(models/bookmark.clj:50): $row",
                        )
                    }
                    // Card B's description is NULL in the database, so the key must be gone.
                    val cardB = rowFor(rows, comparison.dataset.row(FixtureKey.CARD_B), side)
                    assertTrue(
                        !cardB.containsKey(KEY_DESCRIPTION),
                        "The $side Card B row carries a `$KEY_DESCRIPTION`, but its `report_card." +
                            "description` is NULL and must be dropped: $cardB",
                    )
                    // And no row may contain an explicit null under any key.
                    rows.forEach { row ->
                        val nulls = row.filterValues { it == null }.keys
                        assertTrue(
                            nulls.isEmpty(),
                            "A $side row carries explicit nulls under $nulls. `remove (comp nil? second)` " +
                                "drops them on the retained side and `JsonInclude.NON_NULL` must do the " +
                                "same on the Kotlin side: $row",
                        )
                    }
                }
        }

    /**
     * `card.type` is projected as `report_card.card_type` and keywordized, then rendered
     * as a string on the wire.
     *
     * `[:card.type (mdb/qualify :model/Card :card_type)]` (`models/bookmark.clj:135`)
     * aliases the physical column `card.type`, and `(update :card_type keyword)` (`:66`)
     * keywordizes it -- which the JSON encoder renders as the bare name, as
     * `test/metabase/bookmarks/api_test.clj:83` independently confirms. Card A is a
     * `model` and Card B a `question`, so both a non-default and the default value are
     * covered.
     */
    private fun keywordizesTheCardTypeProjection(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("card_type comes from the physical `card.type` column, as a wire string") {
            listOf(
                FixtureKey.CARD_A to CARD_A_TYPE,
                FixtureKey.CARD_B to CARD_B_TYPE,
            ).forEach { (key, expectedType) ->
                val expected = comparison.dataset.row(key)
                listOf(SIDE_REFERENCE to comparison.referenceRows, SIDE_KOTLIN to comparison.kotlinRows)
                    .forEach { (side, rows) ->
                        val row = rowFor(rows, expected, side)
                        assertEquals(
                            expectedType,
                            row[KEY_CARD_TYPE],
                            "The $side ${expected.label} row's `$KEY_CARD_TYPE` should be the string " +
                                "\"$expectedType\", from `card.type` aliased at models/bookmark.clj:135 " +
                                "and keywordized at :66: $row",
                        )
                    }
            }
        }

    /**
     * Raw key shape, un-folded -- which is what stops the canonicalizer from hiding
     * anything.
     *
     * [canonicalRows] lowercases keys and strips a qualifier so an engine-level label-case
     * difference cannot masquerade as a mismatch (H2 uppercases identifiers,
     * `src/metabase/app_db/connection.clj:101-104`). That fold would also hide a genuinely
     * uppercase or still-qualified key, so the RAW keys are asserted here: lowercase
     * snake_case, unqualified, and drawn only from the nine members of the closed
     * `BookmarkResult` map (`models/bookmark.clj:31-44`).
     *
     * The lowercase-alphabetic shape additionally proves the two JSON decoders used by the
     * two sides are equivalent for this payload: `parse-response`'s only key-level
     * divergence from `decode+kw` is that a key which reads as a NUMBER becomes a number
     * (`test/metabase/test/http_client.clj:182-191`), and no key here can.
     */
    private fun onlyEmitsLowercaseSnakeCaseKeysWithinTheClosedResultSchema(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("Raw keys are unqualified lowercase snake_case within the closed BookmarkResult") {
            listOf(SIDE_REFERENCE to comparison.referenceRawKeys, SIDE_KOTLIN to comparison.kotlinRawKeys)
                .forEach { (side, rowKeys) ->
                    rowKeys.forEachIndexed { index, keys ->
                        keys.forEach { key ->
                            assertTrue(
                                SNAKE_CASE_KEY.matches(key),
                                "$side row $index has key '$key', which is not unqualified lowercase " +
                                    "snake_case. The canonicalizer folds case and strips a qualifier, so " +
                                    "this assertion is what keeps that fold from hiding a real " +
                                    "difference.",
                            )
                            assertTrue(
                                key in BOOKMARK_RESULT_KEYS,
                                "$side row $index has key '$key', which is not one of the nine members of " +
                                    "the closed `BookmarkResult` map (models/bookmark.clj:31-44): " +
                                    "$BOOKMARK_RESULT_KEYS",
                            )
                        }
                        assertTrue(
                            REQUIRED_RESULT_KEYS.all { it in keys },
                            "$side row $index is missing one of the four non-optional `BookmarkResult` " +
                                "keys $REQUIRED_RESULT_KEYS; it has $keys",
                        )
                    }
                }
        }

    /**
     * `created_at` reaches neither side, which is both a contract and a proof.
     *
     * The contract: `normalize-bookmark-result` ends with
     * `select-keys [:item_id :type :name :card_type :description :display :authority_level
     * :is_remote_synced]` then `assoc :id` (`models/bookmark.clj:68-70`), so the column
     * that drives the ORDER BY is dropped from every row.
     *
     * The proof: `parse-response` coerces the values of nine date-named keys
     * (`test/metabase/test/http_client.clj:146-180`) while `decode+kw` does not, so the
     * two decoders would diverge on a payload containing one. None of the nine appears, so
     * they cannot -- which is what licenses comparing an HTTP-decoded response against a
     * `decode+kw` projection at all.
     */
    private fun omitsCreatedAtFromEveryRow(comparison: Comparison): DynamicTest =
        DynamicTest.dynamicTest("No row carries created_at or any other date-coerced key") {
            listOf(SIDE_REFERENCE to comparison.referenceRawKeys, SIDE_KOTLIN to comparison.kotlinRawKeys)
                .forEach { (side, rowKeys) ->
                    rowKeys.forEachIndexed { index, keys ->
                        val dateKeys = keys.filter { it in AUTO_DESERIALIZED_DATE_KEYS }
                        assertTrue(
                            dateKeys.isEmpty(),
                            "$side row $index carries the date-named key(s) $dateKeys. " +
                                "`normalize-bookmark-result`'s select-keys drops every timestamp " +
                                "(models/bookmark.clj:68-69), and a date key would additionally make the " +
                                "two sides' JSON decoders inequivalent " +
                                "(test/metabase/test/http_client.clj:146-180).",
                        )
                    }
                }
        }

    // =============================================================================
    // Region 9 -- connection acquisition (AAP 0.7.2, AAP 0.10.3)
    // =============================================================================

    /**
     * A `DataSource` over one JDBC URL that counts what it hands out.
     *
     * Used only as the SECOND application database of
     * [appDbDataSourceResolvesTheApplicationDbOnEveryAcquisition]. It exists because
     * `metabase.app-db.connection/application-db` requires a real
     * `javax.sql.DataSource` (its precondition at `src/metabase/app_db/connection.clj:80`)
     * and because a distinguishable second database makes the assertion decisive rather
     * than circumstantial: the connection reports a different URL AND this object records
     * that it, not the host's pool, was asked.
     *
     * An in-memory H2 database with no `DB_CLOSE_DELAY` disappears when the connection
     * closes, so nothing is left behind and no schema is created anywhere. The driver is
     * already on the classpath (`deps.edn:52`); nothing here modifies or replaces a JDBC
     * driver, which AAP 0.9.2 forbids -- it only asks `DriverManager` for a connection,
     * with an explicit class load as the fallback for a `DriverManager` whose
     * service-loader scan has not yet run.
     */
    private class CountingDriverManagerDataSource(private val url: String) : DataSource {

        private val acquisitionCount = java.util.concurrent.atomic.AtomicInteger()

        /** How many connections have been requested from this data source. */
        val acquisitions: Int get() = acquisitionCount.get()

        override fun getConnection(): Connection {
            acquisitionCount.incrementAndGet()
            return open { DriverManager.getConnection(url) }
        }

        override fun getConnection(username: String?, password: String?): Connection {
            acquisitionCount.incrementAndGet()
            return open { DriverManager.getConnection(url, username, password) }
        }

        private fun open(attempt: () -> Connection): Connection =
            try {
                attempt()
            } catch (noDriver: java.sql.SQLException) {
                runCatching { Class.forName(H2_DRIVER_CLASS) }
                    .onFailure { noDriver.addSuppressed(it) }
                    .getOrElse { throw noDriver }
                attempt()
            }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> unwrap(iface: Class<T>): T =
            if (iface.isInstance(this)) this as T else throw java.sql.SQLException("Not a wrapper for $iface")

        override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

        override fun getLogWriter(): PrintWriter? = null

        override fun setLogWriter(out: PrintWriter?) = Unit

        override fun getLoginTimeout(): Int = 0

        override fun setLoginTimeout(seconds: Int) = Unit

        override fun getParentLogger(): Logger =
            Logger.getLogger(CountingDriverManagerDataSource::class.java.name)

        override fun toString(): String = "CountingDriverManagerDataSource($url)"
    }

    /** The JDBC URL a data source's next connection reports, then closes it. */
    private fun connectionUrl(dataSource: DataSource): String =
        dataSource.connection.use { connection ->
            connection.metaData.url
                ?: fail("A connection from $dataSource reports no JDBC URL, so the two databases cannot be told apart.")
        }

    /**
     * `AppDbDataSource` resolves the host's CURRENT application database on every
     * acquisition, and caches neither the data source nor a connection.
     *
     * ## Why this property is load-bearing (AAP 0.7.2)
     *
     * Capturing a `DataSource` when the module's Spring context starts would freeze
     * whatever application database was bound at that moment. The test harness and the CLI
     * tooling both rebind it: the `:test` alias runs against an in-memory H2 created after
     * boot (`deps.edn:346-361`) and the application-database matrix switches engines per
     * job. Late resolution is what makes ONE Spring context correct across H2, PostgreSQL
     * and MySQL -- which is also what the golden-dataset comparison above depends on.
     *
     * ## Why the acquisition is directed at the dynamic Var and not at the pool
     *
     * `metabase.app-db.core/data-source` returns the RAW pool
     * (`src/metabase/app_db/connection.clj:112-116`) and so bypasses the read lock, while
     * the `ApplicationDB` record implements `javax.sql.DataSource` itself and takes that
     * lock around both acquisition arities (`:46-58`). Reading the dynamic Var inherits
     * the gate for free, which is the property
     * [appDbDataSourceBlocksWhileTheApplicationDbWriteLockIsHeld] then measures.
     *
     * ## How the two databases are told apart
     *
     * The second database is an in-memory H2 with a random name, so
     * `Connection.getMetaData().getURL()` differs from the host's on every engine, and its
     * data source counts what it was asked for. Both facts are asserted: a URL change
     * alone could in principle come from somewhere else, and an acquisition count alone
     * would not show which database answered.
     *
     * `metabase.app-db.connection/application-db` is used to build it because the record
     * factories `->ApplicationDB` and `map->ApplicationDB` are made private at `:60-61`;
     * `metabase.app-db.core/do-with-application-db` (`:178-182`) does the binding and
     * restores it, so nothing leaks past this method even if an assertion fails inside.
     * The binding is thread-local, which is why the probe runs on this same thread.
     */
    @Test
    @DisplayName("AppDbDataSource resolves the current application database on every acquisition")
    fun appDbDataSourceResolvesTheApplicationDbOnEveryAcquisition() {
        // Constructed ONCE, before any rebinding, so a cached data source would be caught.
        val dataSource = AppDbDataSource()
        val hostUrl = connectionUrl(dataSource)

        val scratchName = "mb-verification-late-bind-" + UUID.randomUUID().toString().take(TOKEN_LENGTH)
        val scratch = CountingDriverManagerDataSource("jdbc:h2:mem:$scratchName")
        val secondDatabase = applicationDbFn.invoke(keyword(ENGINE_H2), scratch)
            ?: fail("`$APP_DB_CONNECTION_NS/$APPLICATION_DB_FN` returned nil for a scratch H2 data source.")

        val observedUrl: String = unbox(
            doWithApplicationDbFn.invoke(secondDatabase, Thunk { connectionUrl(dataSource) }),
            "$APP_DB_CORE_NS/$DO_WITH_APPLICATION_DB_VAR",
        )

        assertEquals(
            1,
            scratch.acquisitions,
            "The rebound application database's data source was asked for " +
                "${scratch.acquisitions} connections rather than exactly one. `AppDbDataSource` must " +
                "resolve the dynamic Var on EVERY acquisition; a cached data source would have gone " +
                "straight to the host's pool instead.",
        )
        assertTrue(
            observedUrl.contains(scratchName),
            "While the second application database was bound, the same `AppDbDataSource` instance still " +
                "handed out a connection to '$observedUrl' rather than to the scratch database " +
                "'$scratchName'. It is caching the data source it resolved, which would freeze one " +
                "engine into a long-lived Spring context (AAP 0.7.2).",
        )
        assertTrue(
            observedUrl != hostUrl,
            "The rebound database reports the same JDBC URL as the host ('$hostUrl'), so this test " +
                "cannot tell the two apart and proves nothing.",
        )
        assertEquals(
            hostUrl,
            connectionUrl(dataSource),
            "After the binding was popped the same `AppDbDataSource` instance did not return to the " +
                "host's application database. `$APP_DB_CORE_NS/$DO_WITH_APPLICATION_DB_VAR` restores the " +
                "previous binding, so a lingering value means the resolution is not per-acquisition.",
        )
        assertEquals(
            1,
            scratch.acquisitions,
            "The scratch data source was asked for another connection after its binding was popped.",
        )
    }

    /**
     * An acquisition through `AppDbDataSource` BLOCKS while the application database's
     * write lock is held, and completes once it is released.
     *
     * ## Two threads, and why that is not optional
     *
     * `ApplicationDB`'s `lock` is a `ReentrantReadWriteLock`
     * (`src/metabase/app_db/connection.clj:13-14,44,89`), and its own comment at `:33-43`
     * records both that holding the write lock prevents new acquisitions and that the lock
     * is REENTRANT. So a thread holding the write lock can still take the read lock
     * immediately -- an acquisition attempted on the locking thread would succeed and the
     * assertion would pass vacuously. The write lock is therefore held here and the
     * acquisition attempted on a separate thread, with a BOUNDED
     * `Future.get(timeout, unit)`.
     *
     * ## Why the acquisition is direct, and not an HTTP request
     *
     * Driving `mt/user-http-request` from a lock-holding thread would hang the build
     * forever, not fail it. `client` delegates to `client-full-response`
     * (`test/metabase/test/http_client.clj:522`), whose body is
     * `@(future (-mock-client parsed))` (`:480`) with NO timeout -- the bounded wait exists
     * only on `client-real-response` (`:490`). The work therefore runs on a pool thread
     * that does not hold this thread's write lock, blocks on the read lock, and is
     * dereferenced without a deadline. The docstring at `:518-519` claiming the call site
     * and the API execution share a thread is stale; the code is the authority.
     *
     * That future is not a defect and is not "fixed" here: the comment at `:477-478`
     * records that it exists for interrupt hygiene, and it sits ABOVE the Ring handler in
     * test infrastructure rather than between handler and controller, so AAP 0.2.4's
     * synchronous-dispatch rule is untouched.
     *
     * ## The gate this measures
     *
     * `metabase.testing-api` holds this write lock exclusively while restoring the
     * application database from a SQL dump. A module that bypassed the lock -- by holding
     * the raw pool from `metabase.app-db.core/data-source` (`:112-116`) instead of
     * resolving the record -- would keep handing out connections mid-restore.
     *
     * The write lock is released in a `finally`, unconditionally: a leaked write lock
     * would hang every subsequent test in this JVM, including the sibling classes.
     */
    @Test
    @DisplayName("An AppDbDataSource acquisition blocks while the ApplicationDB write lock is held")
    fun appDbDataSourceBlocksWhileTheApplicationDbWriteLockIsHeld() {
        val applicationDb = ClojureRuntime.deref(APP_DB_CONNECTION_NS, APPLICATION_DB_DYNAMIC_VAR)
        val lock = valueAt(applicationDb, lockKeyword) as? ReentrantReadWriteLock
            ?: fail(
                "`$APP_DB_CONNECTION_NS/$APPLICATION_DB_DYNAMIC_VAR` carries no `:lock` " +
                    "ReentrantReadWriteLock (got ${describe(valueAt(applicationDb, lockKeyword))}). The " +
                    "field is declared at src/metabase/app_db/connection.clj:44 and constructed at :89.",
            )
        val dataSource = AppDbDataSource()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "blitzy-appdb-acquisition").apply { isDaemon = true }
        }
        var pending: Future<Connection>? = null
        var writeLocked = false
        try {
            lock.writeLock().lock()
            writeLocked = true
            val submitted: Future<Connection> = executor.submit(Callable { dataSource.connection })
            pending = submitted

            assertFailsWith<TimeoutException>(
                message = "An acquisition through `AppDbDataSource` completed within " +
                    "${BLOCKED_ACQUISITION_TIMEOUT_MS}ms while this thread held the ApplicationDB WRITE " +
                    "lock. It must block: `ApplicationDB.getConnection` takes the read lock " +
                    "(src/metabase/app_db/connection.clj:46-51), and a module that reached the raw pool " +
                    "from `$APP_DB_CORE_NS/data-source` (:112-116) instead would keep serving " +
                    "connections while `metabase.testing-api` restores the database from a dump.",
            ) {
                submitted.get(BLOCKED_ACQUISITION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }

            lock.writeLock().unlock()
            writeLocked = false

            val connection = submitted.get(RELEASED_ACQUISITION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            pending = null
            try {
                assertNotNull(
                    connection,
                    "Releasing the write lock did not let the pending acquisition produce a connection.",
                )
                assertTrue(
                    !connection.isClosed,
                    "The acquisition completed after the write lock was released but handed back a closed " +
                        "connection.",
                )
            } finally {
                connection.close()
            }
        } finally {
            // Unlock FIRST: waiting on the pending acquisition while still holding the write
            // lock would deadlock this cleanup.
            if (writeLocked) {
                lock.writeLock().unlock()
            }
            pending?.let { future ->
                runCatching { future.get(RELEASED_ACQUISITION_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    .getOrNull()
                    ?.let { leaked -> runCatching { leaked.close() } }
            }
            executor.shutdownNow()
        }
    }

    // =============================================================================
    // Region 10 -- constants
    // =============================================================================
    //
    // Namespaces, vars, model names, table names, column names and fixture values are
    // named once here so a failure message cites the same identifier the call used, and so
    // the whole (test-only) Clojure surface this class touches can be read off one block.

    private companion object {

        // ---- Clojure namespaces ------------------------------------------------
        const val CLOJURE_CORE_NS = "clojure.core"
        const val TOUCAN_NS = "toucan2.core"
        const val WITH_TEMP_NS = "toucan2.tools.with-temp"
        const val BOOKMARK_MODEL_NS = "metabase.bookmarks.models.bookmark"
        const val APP_DB_CORE_NS = "metabase.app-db.core"
        const val APP_DB_CONNECTION_NS = "metabase.app-db.connection"
        const val JSON_NS = "metabase.util.json"
        const val TEST_NS = "metabase.test"
        const val TEST_INITIALIZE_NS = "metabase.test.initialize"
        const val TEST_UTIL_NS = "metabase.test.util"
        const val BRIDGE_NS = "metabase.compat.test-bridge"

        // ---- Clojure vars ------------------------------------------------------
        const val BOOKMARKS_FOR_USER_VAR = "bookmarks-for-user"
        const val USER_HTTP_REQUEST_VAR = "user-http-request"
        const val USER_TO_ID_VAR = "user->id"
        const val INITIALIZE_IF_NEEDED_VAR = "initialize-if-needed!"
        const val DB_TYPE_VAR = "db-type"
        const val DO_WITH_APPLICATION_DB_VAR = "do-with-application-db"

        /** The PUBLIC `ApplicationDB` constructor; the record factories are private at `:60-61`. */
        const val APPLICATION_DB_FN = "application-db"

        /** The dynamic Var holding the current application database. Earmuffed, hence the name. */
        const val APPLICATION_DB_DYNAMIC_VAR = "*application-db*"

        const val WITH_TEMP_DEFAULTS_VAR = "with-temp-defaults"
        const val INSERT_RETURNING_INSTANCES_VAR = "insert-returning-instances!"
        const val INSERT_VAR = "insert!"
        const val DELETE_VAR = "delete!"
        const val SELECT_ONE_VAR = "select-one"
        const val QUERY_ONE_VAR = "query-one"
        const val JSON_ENCODE_VAR = "encode"
        const val JSON_DECODE_KW_VAR = "decode+kw"
        const val DO_WITH_SESSION_PRINCIPAL_VAR = "do-with-session-principal"

        /** The keyword namespace every Metabase model keyword sits in: `:model/Card` and friends. */
        const val MODEL_KEYWORD_NS = "model"

        // ---- harness ------------------------------------------------------------
        const val INITIALIZE_STEP_DB = "db"
        const val INITIALIZE_STEP_TEST_USERS = "test-users"
        const val INITIALIZE_STEP_WEB_SERVER = "web-server"
        const val TEST_USER_RASTA = "rasta"

        // ---- the endpoint under test -------------------------------------------
        const val HTTP_METHOD_GET = "get"
        const val HTTP_OK = 200
        const val BOOKMARK_ENDPOINT = "bookmark"
        const val ROUTE_PREFIX = "/bookmark"
        const val BOOKMARKS_IMPL_PROPERTY = "mb.bookmarks.impl"
        const val ROLLBACK_IMPL_CLOJURE = "clojure"
        const val ARTIFACTS_DIR_PROPERTY = "mb.backend.verification.artifacts.dir"
        const val SQL_ARTIFACT_PREFIX = "bookmarks-union-query-sql"

        // ---- models -------------------------------------------------------------
        const val MODEL_CARD = "Card"
        const val MODEL_DASHBOARD = "Dashboard"
        const val MODEL_COLLECTION = "Collection"
        const val MODEL_DOCUMENT = "Document"
        const val MODEL_EXPLORATION = "Exploration"
        const val MODEL_CARD_BOOKMARK = "CardBookmark"
        const val MODEL_DASHBOARD_BOOKMARK = "DashboardBookmark"
        const val MODEL_COLLECTION_BOOKMARK = "CollectionBookmark"
        const val MODEL_DOCUMENT_BOOKMARK = "DocumentBookmark"
        const val MODEL_EXPLORATION_BOOKMARK = "ExplorationBookmark"
        const val MODEL_BOOKMARK_ORDERING = "BookmarkOrdering"

        // ---- physical tables ----------------------------------------------------
        // The five item tables the union LEFT JOINs but never writes
        // (models/bookmark.clj:152-162), named as the query names them.
        const val TABLE_CARD = "report_card"
        const val TABLE_DASHBOARD = "report_dashboard"
        const val TABLE_COLLECTION = "collection"
        const val TABLE_DOCUMENT = "document"
        const val TABLE_EXPLORATION = "exploration"

        /**
         * The six bookmark-owned tables (`models/bookmark.clj:13-18`), lowercase so they
         * double as the SQL-capture filter. `bookmark_ordering` is last because it is the
         * odd one out: no `created_at` column, and a unique `(user_id, ordering)`.
         */
        val BOOKMARK_TABLES: List<String> = listOf(
            "card_bookmark",
            "dashboard_bookmark",
            "collection_bookmark",
            "document_bookmark",
            "exploration_bookmark",
            "bookmark_ordering",
        )

        // ---- column and result keys ---------------------------------------------
        const val KEY_ID = "id"
        const val KEY_TYPE = "type"
        const val KEY_ITEM_ID = "item_id"
        const val KEY_NAME = "name"
        const val KEY_DESCRIPTION = "description"
        const val KEY_DISPLAY = "display"
        const val KEY_CARD_TYPE = "card_type"
        const val KEY_AUTHORITY_LEVEL = "authority_level"
        const val KEY_IS_REMOTE_SYNCED = "is_remote_synced"
        const val KEY_ARCHIVED = "archived"
        const val KEY_USER_ID = "user_id"
        const val KEY_CREATED_AT = "created_at"
        const val KEY_ORDERING = "ordering"
        const val KEY_COLLECTION_ID = "collection_id"
        const val KEY_CARD_ID = "card_id"
        const val KEY_DASHBOARD_ID = "dashboard_id"
        const val KEY_DOCUMENT_ID = "document_id"
        const val KEY_EXPLORATION_ID = "exploration_id"

        /** The nine members of the closed `BookmarkResult` map (`models/bookmark.clj:31-44`). */
        val BOOKMARK_RESULT_KEYS: Set<String> = setOf(
            KEY_ID,
            KEY_TYPE,
            KEY_ITEM_ID,
            KEY_NAME,
            KEY_AUTHORITY_LEVEL,
            KEY_IS_REMOTE_SYNCED,
            KEY_CARD_TYPE,
            KEY_DESCRIPTION,
            KEY_DISPLAY,
        )

        /** The four `BookmarkResult` members that are NOT `{:optional true}`, so must always appear. */
        val REQUIRED_RESULT_KEYS: Set<String> = setOf(KEY_ID, KEY_TYPE, KEY_ITEM_ID, KEY_NAME)

        /**
         * `auto-deserialize-dates-keys` from `test/metabase/test/http_client.clj:146-147`.
         *
         * The HTTP client coerces the VALUES of these keys while
         * `metabase.util.json/decode+kw` does not, so the two decoders are equivalent only
         * on a payload containing none of them -- which is what
         * `omitsCreatedAtFromEveryRow` establishes.
         */
        val AUTO_DESERIALIZED_DATE_KEYS: Set<String> = setOf(
            KEY_CREATED_AT,
            "updated_at",
            "last_login",
            "date_joined",
            "started_at",
            "finished_at",
            "last_analyzed",
            "last_used_at",
            "last_viewed_at",
        )

        // ---- Honey SQL clause keys ----------------------------------------------
        const val HONEY_UPDATE = "update"
        const val HONEY_SET = "set"
        const val HONEY_WHERE = "where"
        const val HONEY_DELETE_FROM = "delete-from"
        const val HONEY_EQUALS = "="

        // ---- bookmark types (`Models` at src/metabase/bookmarks/api.clj:14-17) --
        const val TYPE_CARD = "card"
        const val TYPE_DASHBOARD = "dashboard"
        const val TYPE_COLLECTION = "collection"
        const val TYPE_DOCUMENT = "document"
        const val TYPE_EXPLORATION = "exploration"

        // ---- engines ------------------------------------------------------------
        const val ENGINE_H2 = "h2"
        const val ENGINE_MYSQL = "mysql"
        const val ENGINE_POSTGRES = "postgres"

        // ---- fixture values -----------------------------------------------------
        // `display` and `type` are supplied for BOTH cards because both columns are NOT
        // NULL in the schema; see the class comment.
        const val CARD_A_DESCRIPTION = "Card A description"
        const val CARD_A_DISPLAY = "line"
        const val CARD_A_TYPE = "model"
        const val CARD_B_DISPLAY = "table"
        const val CARD_B_TYPE = "question"
        const val DASHBOARD_DESCRIPTION = "Dashboard description"
        const val OFFICIAL_COLLECTION_DESCRIPTION = "Official collection description"
        const val BOOKMARKED_COLLECTION_DESCRIPTION = "Bookmarked collection description"
        const val EXPLORATION_DESCRIPTION = "Exploration description"
        const val AUTHORITY_LEVEL_OFFICIAL = "official"

        /** Six active bookmarks, per AAP 0.7.1's fixture table. */
        const val ACTIVE_BOOKMARK_COUNT = 6

        // ---- comparison labels and shapes ---------------------------------------
        const val SIDE_KOTLIN = "Kotlin"
        const val SIDE_REFERENCE = "retained Clojure"
        const val TOKEN_LENGTH = 8
        const val MAX_DESCRIBED_LENGTH = 200

        /** Unqualified lowercase snake_case, which every raw result key must already be. */
        val SNAKE_CASE_KEY = Regex("^[a-z][a-z0-9_]*$")

        // ---- the SQL capture ----------------------------------------------------
        /** `java.sql.Connection` methods whose first argument is a SQL string. */
        val SQL_BEARING_METHODS: Set<String> = setOf("prepareStatement", "prepareCall", "nativeSQL")

        // ---- connection-gate timings and the scratch driver ---------------------
        /**
         * How long the blocked acquisition is given to (not) complete.
         *
         * Long enough that a genuinely unblocked acquisition from a warm pool would finish
         * inside it -- so a timeout really does mean blocked -- and short enough that the
         * two-second wait is a rounding error on a suite whose harness alone takes minutes.
         */
        const val BLOCKED_ACQUISITION_TIMEOUT_MS = 2_000L

        /** How long the released acquisition is given. Bounded, so a regression fails rather than hangs. */
        const val RELEASED_ACQUISITION_TIMEOUT_SECONDS = 60L

        /**
         * Loaded reflectively only as a fallback, when `DriverManager` has not yet run its
         * service-loader scan. The driver is already on the classpath (`deps.edn:52`) and
         * nothing here modifies or replaces it (AAP 0.9.2).
         */
        const val H2_DRIVER_CLASS = "org.h2.Driver"
    }
}
