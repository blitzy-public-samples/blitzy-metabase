/*
 * The duplicate-create race, measured against a real application database through the composed
 * retained stack -- the runtime half of QA finding F9-1.
 *
 * ## What is under test, and why it cannot be tested anywhere else
 *
 * `POST /api/bookmark/{model}/{id}` probes for an existing row and then inserts. Those are two
 * statements, so two simultaneous requests from the same user for the same item can both pass the
 * probe; one INSERT wins and the other violates the table's `(user_id, <item>_id)` unique
 * constraint. QA finding **F9-1** measured what the loser then received: a `500` carrying the
 * database's unique-violation message, where the documented duplicate-create contract is
 * `400 "Bookmark already exists"` (AAP 0.4.2, 0.9.1.1).
 *
 * `ExposedBookmarkRepository.create` now translates exactly that conflict, and the translation is
 * only real if three things hold together: a genuine engine raising a genuine constraint violation,
 * a genuine transaction that has genuinely rolled back, and the whole composed request stack in
 * front of it turning the outcome into a wire response. None of those exists in
 * `:bookmarks:test` -- that task has no driver, no pool and no engine, which is why the
 * classification half of the fix is unit-tested there (`BookmarkServiceTest`, section 8) and the
 * behaviour half is here.
 *
 * ## The three things this class asserts
 *
 *  1. **The race, as it actually arrives.** Two simultaneous creates, [ROUNDS_PER_TARGET] rounds per
 *     target, all five targets. Exactly one `200`, exactly one response identical to the SEQUENTIAL
 *     duplicate -- same status, same body bytes, same media type -- and exactly one committed row.
 *     Which mechanism produced the `400` is deliberately not asserted: the loser's probe finding the
 *     row and the loser's INSERT being refused are the same event to a caller, and pinning the
 *     mechanism would make the test flaky about something no consumer can observe.
 *  2. **The race, forced.** A competing transaction inserts the row and holds it uncommitted, so the
 *     request's probe CANNOT see it -- an uncommitted row is invisible under every isolation level
 *     these engines offer -- and the request therefore must proceed to its INSERT and must block
 *     there on the competitor's index entry. Committing the competitor then forces the constraint
 *     violation deterministically. This is the only case in the file that pins the mechanism, and it
 *     is what makes the translation provably exercised rather than probably exercised.
 *  3. **Narrowness, in both directions.** Rolling the competitor back instead leaves no row for the
 *     re-probe to find, and the request must then succeed with `200` -- the recovery must not answer
 *     "already exists" when nothing exists. And a duplicate ordering element, which is a constraint
 *     violation on a path this fix does not touch, must still surface as it did before: AAP 0.7.2
 *     requires the non-atomic ordering replacement and its failure to stay exactly as they are.
 *  4. **The delete-first END STATE of a refused ordering replacement** -- QA finding **Issue 6**, and
 *     the one thing in this file that is about what the database holds rather than about what the
 *     caller was told. `PUT /api/bookmark/ordering` with an `item_id` wider than the 32-bit column
 *     answered a sanitized `500` on both implementations, so the response was never the defect; the
 *     divergence was that the retained leg had already committed its `DELETE` and the ported leg had
 *     not issued one. Committed state is the only way to see that, which is why the case lives here
 *     rather than in the differential harness, whose fixtures are rollback-only. It also cannot live
 *     in the two-leg harness for a second reason: on PostgreSQL the retained leg's refused `INSERT`
 *     aborts the ambient transaction, so a follow-up read inside the same fixture would fail for a
 *     reason unrelated to the measurement. The retained end state is the baseline QA captured (zero
 *     rows); what this asserts is that the ported implementation now reaches it too.
 *
 * ## Why "byte for byte" is asserted the way it is
 *
 * `metabase.test.data.users/user-http-request-full-response` returns the response with its body
 * already through `parse-response` (`test/metabase/test/http_client.clj:194-206`), which for a
 * non-JSON body hands back the decoded String unchanged. The raw octets are therefore not reachable
 * from this side of the client at all. What is compared instead is the UTF-8 encoding of the decoded
 * body against the UTF-8 encoding of the sequential duplicate's decoded body, together with the
 * status and the `Content-Type` -- which is byte equality of the body's content plus the framing
 * that decides how those bytes are read. The absolute length is asserted too, against the 23 bytes
 * QA measured, so a change to the message itself cannot pass by agreeing with itself.
 *
 * ## Committed fixtures, serial execution, and cleanup that cannot mask a failure
 *
 * All three are the same requirements the sibling verification classes state, for the same reasons:
 * the module acquires its own pooled connection through `metabase.compat.AppDbDataSource` and can
 * only see COMMITTED data, so fixtures are plain inserts plus precise deletion rather than
 * `with-temp`; `maxParallelForks = 1` and JUnit's sequential default keep this class from
 * overlapping its siblings, and it must not be made parallel; and cleanup captures the body's
 * outcome first, attaching a cleanup failure as a suppressed exception rather than destroying the
 * finding that mattered.
 *
 * The concurrency here is between two CLIENT calls. It inserts no executor into the dispatch path
 * and therefore does not touch AAP 0.2.4's synchronous-dispatch rule: each request is still one
 * synchronous journey through the Ring handler on one thread, and there are simply two of them.
 */
package metabase.verification

import clojure.lang.IFn
import clojure.lang.Keyword
import metabase.compat.AppDbDataSource
import metabase.compat.ClojureRuntime
import metabase.compat.ModuleClassLoader
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * `PER_CLASS`, so `@BeforeAll` and `@AfterAll` are instance methods and the fixture ids can be
 * ordinary fields. The same choice, for the same reason, as the sibling verification classes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Concurrent duplicate creates answer the duplicate 400 (QA F9-1)")
class BookmarkConcurrentCreateTest {

    // ==============================================================================================
    // Region 1 -- the retained-Clojure surface, named once.
    //
    // AAP 0.5.2's TEST-ONLY allow-list names `backend/module-verification` as a permitted Clojure
    // caller; `toucan2.core`, `metabase.app-db.core` and the `metabase.test` helpers below are a
    // test-only extension of it and ship on no production classpath. Everything is resolved lazily:
    // a field initializer would run when JUnit constructs the class, before `@BeforeAll` has brought
    // the application database up, and `ClojureRuntime.fn` asserts the var is bound.
    // ==============================================================================================

    /** `(clojure.core/apply f args)` -- how the variadic collection constructors are reached. */
    private val applyFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, APPLY_VAR) }

    /** `(clojure.core/hash-map & kvs)`. A `java.util.HashMap` is not `map?`, so this is required. */
    private val hashMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, HASH_MAP_VAR) }

    /** `(clojure.core/vector & elements)`, for Honey SQL forms and the ordering request body. */
    private val vectorFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, VECTOR_VAR) }

    /** `(clojure.core/get m k)` -- reads a key off a Clojure map, record or Toucan instance. */
    private val getFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, GET_VAR) }

    /** `(clojure.core/merge & maps)` -- fixture overrides over a model's `with-temp-defaults`. */
    private val mergeFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, MERGE_VAR) }

    /** `(toucan2.tools.with-temp/with-temp-defaults model)` -- the attribute map `mt/with-temp` uses. */
    private val withTempDefaultsFn: IFn by lazy { ClojureRuntime.fn(WITH_TEMP_NS, WITH_TEMP_DEFAULTS_VAR) }

    /** `(toucan2.core/insert-returning-instances! model row)` -- committed fixture rows. */
    private val insertReturningInstancesFn: IFn by lazy {
        ClojureRuntime.fn(TOUCAN_NS, INSERT_RETURNING_INSTANCES_VAR)
    }

    /** `(toucan2.core/delete! model :id id)` -- fixture cleanup through the model's own path. */
    private val deleteFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, DELETE_VAR) }

    /** `(metabase.app-db.core/query honey-sql-map)` -- row counting and row removal. */
    private val queryFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CORE_NS, QUERY_VAR) }

    /** `(metabase.app-db.core/db-type)` -- `:h2`, `:postgres` or `:mysql`, for the evidence file. */
    private val dbTypeFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CORE_NS, DB_TYPE_VAR) }

    /**
     * `(mt/user-http-request-full-response user method endpoint body?)`.
     *
     * The full-response client and not `user-http-request`, because the status and the
     * `Content-Type` are half of what this class compares. The expected-status argument is
     * deliberately NOT passed: it is optional (`http_client.clj:425-431`), and supplying it would
     * route the comparison through `check-status-code`, which delegates to `clojure.test/is` -- a
     * no-op outside a `deftest`, so a wrong status would be recorded nowhere and the run would go
     * green having asserted nothing. Every status here is asserted in Kotlin instead.
     */
    private val fullResponseFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, USER_HTTP_REQUEST_FULL_VAR) }

    /** `(mt/user->id :rasta)`. Engines return `Integer` or `Long`, so the result is never cast. */
    private val userToIdFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, USER_TO_ID_VAR) }

    /** `(metabase.test.initialize/initialize-if-needed! & steps)`. */
    private val initializeIfNeededFn: IFn by lazy {
        ClojureRuntime.fn(TEST_INITIALIZE_NS, INITIALIZE_IF_NEEDED_VAR)
    }

    // ---------------------------------------------------------------------------------------------
    // Interned keywords and small builders.
    // ---------------------------------------------------------------------------------------------

    /** An unqualified keyword, e.g. `:rasta`, `:post`, `:status`. */
    private fun keyword(name: String): Any = ClojureRuntime.keyword(null, name)

    /** A `:model/<Name>` keyword. */
    private fun modelKeyword(name: String): Any = ClojureRuntime.keyword(MODEL_KEYWORD_NS, name)

    /** `(hash-map k1 v1 ...)` from Kotlin pairs, via `apply` so the arity is unbounded. */
    private fun clojureMap(vararg entries: Pair<Any, Any?>): Any {
        val flattened = ArrayList<Any?>(entries.size * 2)
        entries.forEach { (key, value) ->
            flattened.add(key)
            flattened.add(value)
        }
        return applyFn.invoke(hashMapFn, flattened)
            ?: fail("`$CLOJURE_CORE_NS/$HASH_MAP_VAR` returned nil for ${entries.size} entries.")
    }

    /** `(vector e1 e2 ...)` from Kotlin values. */
    private fun clojureVector(vararg elements: Any?): Any =
        applyFn.invoke(vectorFn, elements.toMutableList())
            ?: fail("`$CLOJURE_CORE_NS/$VECTOR_VAR` returned nil for ${elements.size} elements.")

    /** Reads `key` off a Clojure map through `clojure.core/get`. */
    private fun valueAt(source: Any?, key: Any): Any? = getFn.invoke(source, key)

    /** A short, safe description of an unexpected value, for failure messages. */
    private fun describe(value: Any?): String =
        if (value == null) {
            "nil"
        } else {
            "a ${value.javaClass.name} (${value.toString().take(MAX_DESCRIBED_LENGTH)})"
        }

    /** Narrows a JDBC-sourced or Clojure-sourced numeric to `Long`. */
    private fun asLong(value: Any?, what: String): Long =
        (value as? Number)?.toLong()
            ?: fail("Expected $what to be a number, but it was ${describe(value)}.")

    // ==============================================================================================
    // Region 2 -- the harness, the engine and the route guard
    // ==============================================================================================

    /** `(mt/user->id :rasta)`, resolved once the harness is up. */
    private val rastaId: Long by lazy {
        asLong(userToIdFn.invoke(keyword(TEST_USER_RASTA)), "`$TEST_NS/$USER_TO_ID_VAR :rasta`")
    }

    /** The engine as the retained code sees it: `h2`, `postgres` or `mysql`. Evidence only. */
    private val engine: String by lazy {
        (dbTypeFn.invoke() as? Keyword)?.name
            ?: fail("`$APP_DB_CORE_NS/$DB_TYPE_VAR` did not return a keyword.")
    }

    /**
     * Two client threads, created once.
     *
     * Exactly two, because every race in this file is between exactly two callers. A larger pool
     * would let a round's threads be scheduled against a thread still winding down from the previous
     * round, which is noise in a measurement whose whole subject is timing.
     */
    private val clients: ExecutorService by lazy { Executors.newFixedThreadPool(RACING_CALLERS) }

    /**
     * The host `DataSource`, for the competing transaction of the forced race.
     *
     * `AppDbDataSource` resolves the `*application-db*` var of `metabase.app-db.connection` on every
     * acquisition
     * (AAP 0.7.2), so the competitor lands on the same application database the module writes to --
     * which is the whole requirement here, and is also why no second pool and no `DriverManager` URL
     * appear anywhere in this file.
     */
    private val hostDataSource: DataSource by lazy { AppDbDataSource() }

    /**
     * Brings the retained harness up once, in the order the sibling classes established.
     *
     * `metabase.test` first and `initialize-if-needed!` second: `initialize-if-needed!` calls
     * `(System/exit -1)` when a step fails under test (`test/metabase/test/initialize.clj:45-49`),
     * so initializing before `metabase.test` has loaded the `*.init` graph does not fail a test, it
     * kills the JVM with an unattributable exit code. `metabase.test.util` is required for
     * `set-with-temp-defaults!`, which REGISTERS the `with-temp-defaults` methods the fixture below
     * depends on.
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
        assertTheRouteIsServedByTheKotlinModule()
        seedFixture()
        recordEvidence("# Concurrent duplicate create -- QA F9-1")
        recordEvidence("engine: $engine, user: :rasta (id $rastaId), rounds per target: $ROUNDS_PER_TARGET")
    }

    /**
     * Refuses to run against the implementation this fix does not live in.
     *
     * `src/metabase/api_routes/routes.clj:182-184` mounts the retained Clojure handler when
     * `mb.bookmarks.impl` is exactly `"clojure"` and the Kotlin entry point otherwise, and
     * `backend/module-verification/build.gradle.kts` forwards that property into the test JVM on
     * purpose. On the rollback leg the retained handler answers, and the retained handler loses this
     * race with a `500` -- QA measured a `500` loser in 9 of 10 PostgreSQL rounds against it. That is
     * the baseline this correction was approved against (AAP 0.9.2 makes
     * `src/metabase/bookmarks/api.clj` a reference file), so running this class there would report a
     * failure against code nobody is allowed to change. Fail loudly instead of measuring the wrong
     * implementation.
     */
    private fun assertTheRouteIsServedByTheKotlinModule() {
        assertTrue(
            System.getProperty(BOOKMARKS_IMPL_PROPERTY) != ROLLBACK_IMPL_CLOJURE,
            "-D$BOOKMARKS_IMPL_PROPERTY=$ROLLBACK_IMPL_CLOJURE is set, so routes.clj mounts the RETAINED " +
                "Clojure handler at /api/bookmark. The duplicate-create translation of QA F9-1 is in the " +
                "Kotlin module, and the retained implementation deliberately keeps its 500 in this race " +
                "(AAP 0.9.2 forbids modifying src/metabase/bookmarks/api.clj), so this class must not run " +
                "on the rollback leg. Run the rollback leg as the retained Clojure suite (AAP 0.10.3).",
        )
        val artifact = runCatching { ModuleClassLoader.locateModuleArtifact(ROUTE_PREFIX) }
            .getOrElse { failure ->
                fail(
                    "`ModuleClassLoader.locateModuleArtifact(\"$ROUTE_PREFIX\")` could not resolve the " +
                        "shaded bookmarks artifact, so nothing can be serving /api/bookmark from Kotlin: " +
                        "${failure.javaClass.name}: ${failure.message}. Run `bb backend-publish` if this " +
                        "is a bare JUnit invocation.",
                )
            }
        assertNotNull(
            artifact,
            "`ModuleClassLoader.locateModuleArtifact(\"$ROUTE_PREFIX\")` returned no URL for the shaded " +
                "module artifact.",
        )
    }

    // ==============================================================================================
    // Region 3 -- the five targets and the one fixture they share
    // ==============================================================================================

    /**
     * One bookmark target: its URL segment, its item model, its bookmark table and the physical
     * item-id column of that table.
     *
     * All five are exercised because each has its own table and its own unique constraint
     * (AAP 0.4.2 lists them), and a translation that worked for `card_bookmark` and not for
     * `exploration_bookmark` would be a per-table defect this class exists to exclude.
     */
    private class Target(
        val urlSegment: String,
        val itemModel: String,
        val bookmarkTable: String,
        val itemIdColumn: String,
    ) {
        override fun toString(): String = urlSegment
    }

    private val targets: List<Target> = listOf(
        Target(SEGMENT_CARD, MODEL_CARD, TABLE_CARD_BOOKMARK, KEY_CARD_ID),
        Target(SEGMENT_DASHBOARD, MODEL_DASHBOARD, TABLE_DASHBOARD_BOOKMARK, KEY_DASHBOARD_ID),
        Target(SEGMENT_COLLECTION, MODEL_COLLECTION, TABLE_COLLECTION_BOOKMARK, KEY_COLLECTION_ID),
        Target(SEGMENT_DOCUMENT, MODEL_DOCUMENT, TABLE_DOCUMENT_BOOKMARK, KEY_DOCUMENT_ID),
        Target(SEGMENT_EXPLORATION, MODEL_EXPLORATION, TABLE_EXPLORATION_BOOKMARK, KEY_EXPLORATION_ID),
    )

    /** The item id each target bookmarks, and the rows to remove afterwards. */
    private val itemIds: MutableMap<String, Long> = LinkedHashMap()
    private val createdItems: MutableList<Pair<String, Long>> = mutableListOf()
    private val createdCollections: MutableList<Long> = mutableListOf()

    /**
     * One readable item per target, committed.
     *
     * Two collections rather than one: `containerId` holds the card, dashboard, document and
     * exploration -- mirroring `test/metabase/bookmarks/api_test.clj:169-170` and `:208-209`, which
     * create documents and explorations inside a collection -- while `bookmarkTargetId` is a
     * separate root-level collection so that bookmarking a collection never also means bookmarking
     * the container of the other four. Both sit at the root, where the `All Users` group has read
     * permission in the test fixtures, so `:rasta` passes the create path's read check; and both
     * carry no Library `:type`, so the collection create path's content validation permits them
     * under the enterprise implementation as well as the OSS no-op (AAP 0.7.5).
     *
     * One item per target and not one per round: a round is made independent by removing the
     * bookmark row it wrote, which is cheaper than creating 50 items and asserts the same thing --
     * every round starts with no row for its (user, item) pair, which is the only precondition the
     * race has.
     */
    private fun seedFixture() {
        val token = FIXTURE_TOKEN_PREFIX + UUID.randomUUID().toString().take(TOKEN_LENGTH)
        val containerId = insertModelRow(MODEL_COLLECTION, keyword(KEY_NAME) to "$token container")
        createdCollections += containerId
        val bookmarkTargetId = insertModelRow(MODEL_COLLECTION, keyword(KEY_NAME) to "$token target")
        createdCollections += bookmarkTargetId

        targets.forEach { target ->
            val itemId = when (target.itemModel) {
                MODEL_COLLECTION -> bookmarkTargetId
                else -> insertModelRow(
                    target.itemModel,
                    keyword(KEY_NAME) to "$token ${target.urlSegment}",
                    keyword(KEY_COLLECTION_ID) to containerId,
                ).also { createdItems += target.itemModel to it }
            }
            itemIds[target.urlSegment] = itemId
        }
        // A leaked row from an interrupted earlier run would make round 1 a sequential duplicate for
        // BOTH callers, so the class starts from a known-empty state rather than assuming one.
        sweepBookmarkRows()
    }

    /**
     * Inserts one row of `modelName`, merging [overrides] over the model's `with-temp-defaults`,
     * and returns its generated id.
     *
     * Reusing `with-temp-defaults` is what keeps the seeder honest: a NOT NULL column these tests
     * never think about -- `report_card.dataset_query`, `document.content_type`,
     * `exploration.entity_id` -- is filled exactly as `mt/with-temp` fills it, and a future schema
     * addition is picked up without editing this file. The id is read back rather than predicted,
     * which is what makes it engine-neutral.
     */
    private fun insertModelRow(modelName: String, vararg overrides: Pair<Any, Any?>): Long {
        val model = modelKeyword(modelName)
        val defaults = withTempDefaultsFn.invoke(model)
            ?: fail(
                "`$WITH_TEMP_NS/$WITH_TEMP_DEFAULTS_VAR` returned nil for :$MODEL_KEYWORD_NS/$modelName. " +
                    "Its methods are registered by `set-with-temp-defaults!` in " +
                    "test/metabase/test/util.clj, which `@BeforeAll` requires.",
            )
        val row = if (overrides.isEmpty()) defaults else mergeFn.invoke(defaults, clojureMap(*overrides))
        val inserted = insertReturningInstancesFn.invoke(model, row) as? List<*>
            ?: fail(
                "`$TOUCAN_NS/$INSERT_RETURNING_INSTANCES_VAR` did not return a sequence of instances for " +
                    ":$MODEL_KEYWORD_NS/$modelName.",
            )
        val instance = inserted.firstOrNull()
            ?: fail("Inserting :$MODEL_KEYWORD_NS/$modelName returned an empty sequence of instances.")
        return asLong(valueAt(instance, keyword(KEY_ID)), "the `:id` of the inserted $modelName")
    }

    /** The seeded item id for [target]; a missing entry is a broken fixture, not a skipped test. */
    private fun itemIdOf(target: Target): Long =
        itemIds[target.urlSegment]
            ?: fail("No fixture item was seeded for target '${target.urlSegment}'.")

    /**
     * Removes everything the class created, and reports a leak rather than hiding it.
     *
     * Order is foreign-key safe: bookmark rows, then the four items, then the two collections. Each
     * item goes through `t2/delete!` on its model so the model's own dependent cleanup runs exactly
     * as it does for `with-temp`. Failures are collected so the report names every leaked row rather
     * than only the first, and the client threads are shut down whatever happens -- a leaked pool of
     * two threads would outlive the class and hold the JVM open.
     */
    @AfterAll
    fun removeTheFixture() {
        val failures = mutableListOf<String>()
        runCatching { sweepBookmarkRows() }
            .onFailure { failures += "bookmark rows for user $rastaId: ${it.javaClass.name}: ${it.message}" }
        createdItems.asReversed().forEach { (modelName, id) ->
            runCatching { deleteFn.invoke(modelKeyword(modelName), keyword(KEY_ID), id) }
                .onFailure { failures += ":$MODEL_KEYWORD_NS/$modelName id=$id: ${it.javaClass.name}: ${it.message}" }
        }
        createdCollections.asReversed().forEach { id ->
            runCatching { deleteFn.invoke(modelKeyword(MODEL_COLLECTION), keyword(KEY_ID), id) }
                .onFailure { failures += ":$MODEL_KEYWORD_NS/$MODEL_COLLECTION id=$id: ${it.javaClass.name}: ${it.message}" }
        }
        clients.shutdownNow()
        writeEvidenceFile()
        if (failures.isNotEmpty()) {
            fail(
                "The fixture could not be fully removed, so rows have leaked into the shared application " +
                    "database and the sibling verification classes will see them:\n" +
                    failures.joinToString("\n") { "  - $it" },
            )
        }
    }

    /**
     * Deletes every bookmark and ordering row belonging to `:rasta`.
     *
     * Six tables, because `bookmark_ordering` is written by the narrowness test below and a row left
     * there would reorder a sibling class's list results.
     */
    private fun sweepBookmarkRows() {
        ALL_BOOKMARK_TABLES.forEach { table ->
            queryFn.invoke(
                clojureMap(
                    keyword(HONEY_DELETE_FROM) to keyword(table),
                    keyword(HONEY_WHERE) to clojureVector(keyword(HONEY_EQUALS), keyword(KEY_USER_ID), rastaId),
                ),
            )
        }
    }

    /**
     * Deletes the caller's bookmark row for one (target, item) pair, so the next round starts clean.
     *
     * Raw Honey SQL and not `DELETE /api/bookmark/{model}/{id}`: the delete endpoint is out of this
     * fix's scope and must stay untouched, so the test's own housekeeping is kept off it rather than
     * quietly turning it into a dependency of a create-path measurement.
     */
    private fun deleteBookmarkRow(target: Target, itemId: Long) {
        queryFn.invoke(
            clojureMap(
                keyword(HONEY_DELETE_FROM) to keyword(target.bookmarkTable),
                keyword(HONEY_WHERE) to clojureVector(
                    keyword(HONEY_AND),
                    clojureVector(keyword(HONEY_EQUALS), keyword(KEY_USER_ID), rastaId),
                    clojureVector(keyword(HONEY_EQUALS), keyword(target.itemIdColumn), itemId),
                ),
            ),
        )
    }

    /**
     * How many committed rows exist for one (target, item) pair.
     *
     * `SELECT id` and a Kotlin `size` rather than `SELECT count(*)`: the alias a count would arrive
     * under differs in case between the engines (H2 uppercases identifiers), and counting the
     * returned rows sidesteps that without any per-engine branching. This runs outside any
     * transaction of the module's, so it sees committed state only -- which is exactly the question.
     */
    private fun bookmarkRowCount(target: Target, itemId: Long): Int {
        val rows = queryFn.invoke(
            clojureMap(
                keyword(HONEY_SELECT) to clojureVector(keyword(KEY_ID)),
                keyword(HONEY_FROM) to clojureVector(keyword(target.bookmarkTable)),
                keyword(HONEY_WHERE) to clojureVector(
                    keyword(HONEY_AND),
                    clojureVector(keyword(HONEY_EQUALS), keyword(KEY_USER_ID), rastaId),
                    clojureVector(keyword(HONEY_EQUALS), keyword(target.itemIdColumn), itemId),
                ),
            ),
        ) as? Collection<*>
            ?: fail("`$APP_DB_CORE_NS/$QUERY_VAR` did not return a collection of rows for ${target.bookmarkTable}.")
        return rows.size
    }

    // ==============================================================================================
    // Region 4 -- the HTTP calls and what a response is reduced to
    // ==============================================================================================

    /**
     * One response, reduced to the three things this class compares.
     *
     * @param status the HTTP status.
     * @param body the body as `parse-response` produced it: a Clojure map for the JSON `200`, the
     *   decoded String for the plain-text `400`, `nil` for an empty body.
     * @param contentType the `Content-Type` header, or `null` when the response carries none.
     */
    private class Response(val status: Int, val body: Any?, val contentType: String?)

    /** `POST /api/bookmark/{segment}/{itemId}` as `:rasta`, with no expected status. */
    private fun postBookmark(target: Target, itemId: Long): Response =
        responseOf(
            fullResponseFn.invoke(
                keyword(TEST_USER_RASTA),
                keyword(HTTP_METHOD_POST),
                "$BOOKMARK_ENDPOINT/${target.urlSegment}/$itemId",
            ),
        )

    /** `PUT /api/bookmark/ordering` as `:rasta`, with the supplied Clojure body map. */
    private fun putOrdering(body: Any): Response =
        responseOf(
            fullResponseFn.invoke(
                keyword(TEST_USER_RASTA),
                keyword(HTTP_METHOD_PUT),
                "$BOOKMARK_ENDPOINT/$ORDERING_SEGMENT",
                body,
            ),
        )

    /** Reduces the client's response map to a [Response], failing loudly on anything unexpected. */
    private fun responseOf(raw: Any?): Response {
        val status = (valueAt(raw, keyword(RESPONSE_KEY_STATUS)) as? Number)?.toInt()
            ?: fail(
                "`$TEST_NS/$USER_HTTP_REQUEST_FULL_VAR` returned ${describe(raw)}, which carries no numeric " +
                    "`:status`. Without a status nothing below can be compared.",
            )
        return Response(status, valueAt(raw, keyword(RESPONSE_KEY_BODY)), contentTypeOf(raw))
    }

    /**
     * The `Content-Type` of a response, matched case-insensitively.
     *
     * Ring header maps are plain string-keyed maps with no case normalization, and the two
     * implementations under comparison do not have to agree on the spelling for the header to be the
     * same header -- so the lookup is over the entries rather than by key. A header whose value is a
     * sequence (legal in Ring) is joined, so a list-valued header cannot silently read as `null`.
     */
    private fun contentTypeOf(raw: Any?): String? {
        val headers = valueAt(raw, keyword(RESPONSE_KEY_HEADERS)) as? Map<*, *> ?: return null
        val entry = headers.entries.firstOrNull { (key, _) ->
            (key as? String)?.equals(HEADER_CONTENT_TYPE, ignoreCase = true) == true
        } ?: return null
        return when (val value = entry.value) {
            null -> null
            is String -> value
            is Collection<*> -> value.joinToString(", ")
            else -> value.toString()
        }
    }

    // ==============================================================================================
    // Region 5 -- the sequential duplicate, captured once per target as the comparison baseline
    // ==============================================================================================

    /**
     * What the SEQUENTIAL duplicate answers: the contract every concurrent loser must match.
     *
     * @param status `400`.
     * @param bodyBytes the UTF-8 encoding of the decoded body -- see the file header on what "byte
     *   for byte" means once the client has already decoded it.
     * @param bodyText the decoded body, for failure messages.
     * @param contentType the media type that decides how those bytes are read.
     */
    private class Baseline(
        val status: Int,
        val bodyBytes: ByteArray,
        val bodyText: String,
        val contentType: String?,
    )

    private val baselines: MutableMap<String, Baseline> = LinkedHashMap()

    /**
     * Captures -- once per target -- the response a duplicate create receives with no concurrency at
     * all, and asserts it is the documented contract before anything is compared against it.
     *
     * Two calls: the first must create (so the second is genuinely a duplicate), the second must be
     * the duplicate. Both are asserted here rather than assumed, because a baseline that was itself
     * wrong would make every comparison below agree with the wrong thing. The message is checked
     * against the literal of `src/metabase/bookmarks/api.clj:57` and its length against the 23 bytes
     * QA measured, so the baseline cannot pass by agreeing only with itself.
     *
     * The bookmark row is removed afterwards, so the caller starts its rounds from an empty state.
     */
    private fun baselineFor(target: Target): Baseline = baselines.getOrPut(target.urlSegment) {
        val itemId = itemIdOf(target)
        deleteBookmarkRow(target, itemId)

        val created = postBookmark(target, itemId)
        assertEquals(
            HTTP_OK,
            created.status,
            "The first `POST /api/$BOOKMARK_ENDPOINT/${target.urlSegment}/$itemId` must create the " +
                "bookmark, so that the second is a duplicate. It answered ${created.status} with " +
                "${describe(created.body)}, so this target's fixture item is not bookmarkable and the " +
                "baseline below would measure the wrong thing.",
        )
        assertTrue(
            asLong(valueAt(created.body, keyword(KEY_ID)), "the created row's `id`") > 0,
            "The create response must carry the raw inserted row's positive surrogate `id` " +
                "(api.clj:58; the frontend reads it at frontend/src/metabase/api/bookmark.ts:30-35). " +
                "Body: ${describe(created.body)}.",
        )

        val duplicate = postBookmark(target, itemId)
        assertEquals(
            HTTP_DUPLICATE,
            duplicate.status,
            "The sequential duplicate `POST /api/$BOOKMARK_ENDPOINT/${target.urlSegment}/$itemId` must " +
                "answer $HTTP_DUPLICATE (api.clj:55-57). It answered ${duplicate.status} with " +
                "${describe(duplicate.body)}.",
        )
        val text = duplicate.body as? String
            ?: fail(
                "The duplicate response body must be the plain-text message, which reaches this side as a " +
                    "decoded String. It was ${describe(duplicate.body)}.",
            )
        assertEquals(
            DUPLICATE_MESSAGE,
            text,
            "The duplicate message is the unquoted literal of api.clj:57 and is part of the wire contract.",
        )
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertEquals(
            DUPLICATE_MESSAGE_BYTES,
            bytes.size,
            "QA measured the duplicate body as exactly $DUPLICATE_MESSAGE_BYTES bytes of text/plain. A " +
                "different length means the message itself changed, which no comparison against this " +
                "baseline could detect.",
        )
        assertEquals(1, bookmarkRowCount(target, itemId), "The duplicate must not write a second row.")

        deleteBookmarkRow(target, itemId)
        recordEvidence(
            "baseline ${target.urlSegment}: sequential duplicate = ${duplicate.status} " +
                "'${text}' (${bytes.size} bytes), Content-Type ${duplicate.contentType}",
        )
        Baseline(duplicate.status, bytes, text, duplicate.contentType)
    }

    /**
     * Asserts one response is the duplicate contract, byte for byte and header for header.
     *
     * @param what identifies the round in a failure message, since the interesting failure is
     *   "round 7 of 10 answered 500" and a message that could not say which round would be far less
     *   useful.
     */
    private fun assertIsTheDuplicateResponse(response: Response, baseline: Baseline, what: String) {
        assertEquals(
            baseline.status,
            response.status,
            "$what: the losing caller must receive the same status the SEQUENTIAL duplicate receives " +
                "(${baseline.status}). It received ${response.status} with ${describe(response.body)}. A " +
                "500 here is QA finding F9-1 exactly: the INSERT's unique-constraint violation escaped " +
                "`ExposedBookmarkRepository.create` instead of being translated into " +
                "`BookmarkCreateOutcome.AlreadyExists`.",
        )
        val text = response.body as? String
            ?: fail("$what: the duplicate body must be a decoded String; it was ${describe(response.body)}.")
        assertTrue(
            text.toByteArray(Charsets.UTF_8).contentEquals(baseline.bodyBytes),
            "$what: the losing caller's body must be byte-identical to the sequential duplicate's. " +
                "Expected '${baseline.bodyText}', got '$text'.",
        )
        assertEquals(
            baseline.contentType,
            response.contentType,
            "$what: the duplicate response's media type must match the sequential duplicate's, or the " +
                "same bytes would be read as something else by the caller.",
        )
    }

    // ==============================================================================================
    // Region 6 -- the race as it actually arrives
    // ==============================================================================================

    @TestFactory
    @DisplayName("F9-1: two simultaneous creates answer one 200 and one duplicate 400, one row committed")
    fun simultaneousCreatesAnswerOneCreateAndOneDuplicate(): List<DynamicTest> = targets.map { target ->
        DynamicTest.dynamicTest("${target.urlSegment}: $ROUNDS_PER_TARGET concurrent rounds") {
            val itemId = itemIdOf(target)
            val baseline = baselineFor(target)
            val loserStatuses = mutableListOf<Int>()
            try {
                repeat(ROUNDS_PER_TARGET) { round ->
                    val what = "${target.urlSegment} round ${round + 1}/$ROUNDS_PER_TARGET"
                    val responses = raceTwoCreates(target, itemId, what)

                    val created = responses.filter { it.status == HTTP_OK }
                    assertEquals(
                        1,
                        created.size,
                        "$what: exactly one of the two simultaneous creates must succeed -- the table's " +
                            "unique constraint makes two impossible and one is required, since the item " +
                            "was not bookmarked when the round started. Statuses: " +
                            responses.joinToString { "${it.status} ${describe(it.body)}" },
                    )
                    val loser = responses.first { it !== created.single() }
                    assertIsTheDuplicateResponse(loser, baseline, what)
                    assertEquals(
                        1,
                        bookmarkRowCount(target, itemId),
                        "$what: exactly one row must be committed. Two would mean the unique constraint " +
                            "is not doing its job; zero would mean the winner's row was rolled back by " +
                            "the loser's failure.",
                    )
                    loserStatuses += loser.status
                    deleteBookmarkRow(target, itemId)
                }
            } finally {
                deleteBookmarkRow(target, itemId)
            }
            recordEvidence(
                "race ${target.urlSegment}: ${loserStatuses.size} rounds, loser statuses " +
                    loserStatuses.groupingBy { it }.eachCount() +
                    ", exactly one row committed every round",
            )
        }
    }

    /**
     * Releases two authenticated creates as simultaneously as two threads can be released.
     *
     * A [CyclicBarrier] rather than two bare submissions: the two calls have to start together for
     * the probe-versus-INSERT window to be reachable at all, and a barrier is the cheapest way to
     * pay the thread-start cost before the measurement rather than inside it. The client itself then
     * runs each request in its own `future` (`http_client.clj:475-482`), so the two requests reach
     * the module on two threads regardless of what these two do afterwards.
     *
     * Every failure mode is turned into a test failure with the round named. In particular a throw
     * from the client -- an `ExceptionInfo` for an authentication problem, say -- must not be
     * reported as a status, because it is not one.
     */
    private fun raceTwoCreates(target: Target, itemId: Long, what: String): List<Response> {
        val barrier = CyclicBarrier(RACING_CALLERS)
        val submitted: List<Future<Response>> = (1..RACING_CALLERS).map {
            clients.submit(
                Callable {
                    barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    postBookmark(target, itemId)
                },
            )
        }
        return submitted.mapIndexed { lane, future -> awaitResponse(future, "$what lane ${lane + 1}") }
    }

    /** Waits for one client call, bounded, and reports a throw or a hang as the failure it is. */
    private fun awaitResponse(future: Future<Response>, what: String): Response =
        try {
            future.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            fail(
                "$what: the request threw instead of answering: ${cause.javaClass.name}: ${cause.message}",
                cause,
            )
        } catch (timeout: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            fail(
                "$what: the request did not answer within $REQUEST_TIMEOUT_SECONDS s. A create waits on " +
                    "nothing but its own statements once the competing transaction has ended, so this is a " +
                    "genuine hang rather than slowness.",
                timeout,
            )
        }

    // ==============================================================================================
    // Region 7 -- the race, forced, so the translation is provably exercised
    // ==============================================================================================

    @TestFactory
    @DisplayName("F9-1: an INSERT refused by a committing competitor answers the same duplicate 400")
    fun aRefusedInsertAnswersTheDuplicate(): List<DynamicTest> = targets.map { target ->
        DynamicTest.dynamicTest("${target.urlSegment}: blocked INSERT, competitor commits") {
            val itemId = itemIdOf(target)
            val baseline = baselineFor(target)
            try {
                val observation = forceTheRace(target, itemId, commitCompetitor = true)
                assertTrue(
                    observation.blocked,
                    "${target.urlSegment}: the create completed while a CONFLICTING UNCOMMITTED row " +
                        "existed, which cannot happen -- an uncommitted row is invisible to the probe, so " +
                        "the request must reach its INSERT, and that INSERT cannot proceed while the " +
                        "competitor holds the index entry. Response: ${observation.response.status} " +
                        "${describe(observation.response.body)}. Without the block this case proves " +
                        "nothing about the translation, so it fails rather than passing vacuously.",
                )
                assertIsTheDuplicateResponse(
                    observation.response,
                    baseline,
                    "${target.urlSegment} forced race (competitor committed)",
                )
                assertEquals(
                    1,
                    bookmarkRowCount(target, itemId),
                    "${target.urlSegment}: only the competitor's row may remain. The request's own INSERT " +
                        "was refused and its transaction rolled back, and the recovery must not insert.",
                )
                recordEvidence(
                    "forced-commit ${target.urlSegment}: blocked ${observation.blockedForMillis} ms, " +
                        "answered ${observation.response.status} '${observation.response.body}' after " +
                        "${observation.elapsedMillis} ms, 1 row committed",
                )
            } finally {
                deleteBookmarkRow(target, itemId)
            }
        }
    }

    @TestFactory
    @DisplayName("F9-1 narrowness: an INSERT unblocked by a rolled-back competitor still creates")
    fun aBlockedInsertWhoseConflictDisappearsStillCreates(): List<DynamicTest> = targets.map { target ->
        DynamicTest.dynamicTest("${target.urlSegment}: blocked INSERT, competitor rolls back") {
            val itemId = itemIdOf(target)
            try {
                val observation = forceTheRace(target, itemId, commitCompetitor = false)
                assertTrue(
                    observation.blocked,
                    "${target.urlSegment}: the create must have blocked on the competitor's uncommitted " +
                        "row for this case to be about the recovery at all. Response: " +
                        "${observation.response.status} ${describe(observation.response.body)}.",
                )
                assertEquals(
                    HTTP_OK,
                    observation.response.status,
                    "${target.urlSegment}: the competitor rolled back, so nothing conflicts and nothing " +
                        "exists -- the create must SUCCEED. A ${HTTP_DUPLICATE} here would mean the " +
                        "recovery answers 'already exists' on the strength of the failure alone, without " +
                        "the re-probe that is supposed to decide. Body: ${describe(observation.response.body)}.",
                )
                assertTrue(
                    asLong(valueAt(observation.response.body, keyword(KEY_ID)), "the created row's `id`") > 0,
                    "${target.urlSegment}: the unblocked create must return the raw inserted row, " +
                        "unchanged by having waited. Body: ${describe(observation.response.body)}.",
                )
                assertEquals(
                    1,
                    bookmarkRowCount(target, itemId),
                    "${target.urlSegment}: exactly the request's own row must be committed.",
                )
                recordEvidence(
                    "forced-rollback ${target.urlSegment}: blocked ${observation.blockedForMillis} ms, " +
                        "answered ${observation.response.status} after ${observation.elapsedMillis} ms, " +
                        "1 row committed",
                )
            } finally {
                deleteBookmarkRow(target, itemId)
            }
        }
    }

    /**
     * The premise of the whole translation, asserted against the engine actually running.
     *
     * `SqlIntegrityViolations` recognises a refused INSERT by SQLSTATE class `23`, and that rule is
     * only correct if the engine under test really does report class `23` for **this** statement --
     * the create path's own two-column INSERT into a bookmark table, refused because a competing
     * transaction committed the same (user, item) pair first. The classification itself is unit-tested
     * against stated SQLSTATEs (`BookmarkServiceTest`, section 8); what cannot be unit-tested is
     * whether those stated values are what the engine emits. This is that check, and it runs on
     * whichever of H2, PostgreSQL and MySQL the leg is configured for.
     *
     * It goes through two connections from the HOST pool rather than through the module, because the
     * module deliberately no longer lets this exception out -- translating it is the fix. Reproducing
     * the statement one layer lower is the only way to see the exception the module now catches, and
     * it is the same schema, the same engine and the same statement shape.
     *
     * The observed exception type, SQLSTATE and vendor code are recorded as evidence, so a run's log
     * says which values were actually seen rather than which ones were expected.
     */
    @Test
    @DisplayName("F9-1: the running engine reports SQLSTATE class 23 for the create path's own INSERT")
    fun theEngineReportsClass23ForARefusedBookmarkInsert() {
        val target = targets.first { it.urlSegment == SEGMENT_CARD }
        val itemId = itemIdOf(target)
        deleteBookmarkRow(target, itemId)
        try {
            val refusal = hostDataSource.connection.use { winner ->
                val restoreAutoCommit = winner.autoCommit
                winner.autoCommit = false
                try {
                    insertCompetingRow(winner, target, itemId)
                    val loser = clients.submit(
                        Callable {
                            hostDataSource.connection.use { connection ->
                                val restore = connection.autoCommit
                                connection.autoCommit = false
                                try {
                                    // Blocks on the winner's index entry, then fails once it commits.
                                    insertCompetingRow(connection, target, itemId)
                                    connection.commit()
                                    null
                                } catch (refused: java.sql.SQLException) {
                                    runCatching { connection.rollback() }
                                    refused
                                } finally {
                                    runCatching { connection.autoCommit = restore }
                                }
                            }
                        },
                    )
                    observeBlocking(loser)
                    winner.commit()
                    loser.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    runCatching { winner.autoCommit = restoreAutoCommit }
                }
            }
            assertNotNull(
                refusal,
                "The second INSERT of the same (user_id, ${target.itemIdColumn}) pair SUCCEEDED, so " +
                    "${target.bookmarkTable} is not enforcing its unique constraint on this engine. The " +
                    "duplicate-create contract -- concurrent or sequential -- rests on that constraint.",
            )
            val state = refusal.sqlState
            assertTrue(
                state != null && state.startsWith(INTEGRITY_VIOLATION_CLASS),
                "The engine reported SQLSTATE '$state' for a refused duplicate INSERT into " +
                    "${target.bookmarkTable}, not class $INTEGRITY_VIOLATION_CLASS. " +
                    "`SqlIntegrityViolations` recognises the refusal by that class, so a different one " +
                    "means the F9-1 translation would not fire here and the loser of a race would go " +
                    "back to receiving a 500. Exception: ${refusal.javaClass.name}, vendor code " +
                    "${refusal.errorCode}.",
            )
            recordEvidence(
                "engine refusal: ${refusal.javaClass.name} SQLSTATE=$state vendorCode=${refusal.errorCode} " +
                    "-- '${refusal.message?.lineSequence()?.firstOrNull()?.take(MAX_DESCRIBED_LENGTH)}'",
            )
        } finally {
            deleteBookmarkRow(target, itemId)
        }
    }

    /** What one forced race produced, including the evidence that the request really did block. */
    private class ForcedRace(
        val response: Response,
        val blocked: Boolean,
        val blockedForMillis: Long,
        val elapsedMillis: Long,
    )

    /**
     * Forces the lost-race path deterministically, and observes that it was forced.
     *
     * The mechanism, and why each step is necessary:
     *
     *  1. A competing transaction inserts the caller's row on a host-pool connection and holds it
     *     UNCOMMITTED. An uncommitted row is invisible to another transaction's `SELECT` on all
     *     three engines, so the request's duplicate probe cannot see it.
     *  2. The request is submitted. Having seen nothing, it must proceed to its INSERT, and that
     *     INSERT must wait on the competitor's unique-index entry. There is no third possibility:
     *     it cannot insert while the entry is held and it cannot have found the row.
     *  3. The request is observed still running [BLOCK_OBSERVATION_MILLIS] ms later. That is far
     *     longer than a warm create takes end to end, so it is the wait itself -- and it is why the
     *     window is a whole second rather than the ~150 ms that would merely be suggestive.
     *  4. The competitor commits (or rolls back). Committing makes the waiting INSERT fail with an
     *     integrity-constraint violation -- SQLSTATE 23505 on H2 and PostgreSQL, 23000 on MySQL and
     *     MariaDB -- which is precisely the failure `ExposedBookmarkRepository.create` translates.
     *
     * The observation window is safe on every engine: Metabase configures H2 with
     * `LOCK_TIMEOUT=60000` (`src/metabase/app_db/env.clj:74-75`), MySQL's
     * `innodb_lock_wait_timeout` defaults to 50 s, and PostgreSQL waits indefinitely by default. One
     * second of waiting therefore cannot be mistaken for a lock timeout, which would surface as a
     * different SQLSTATE and a `500`.
     *
     * The connection is always returned to the pool with its transaction settled and its
     * `autoCommit` restored, whatever happens, because a connection left mid-transaction would
     * poison the pool for every later test in this JVM.
     */
    private fun forceTheRace(target: Target, itemId: Long, commitCompetitor: Boolean): ForcedRace {
        deleteBookmarkRow(target, itemId)
        return hostDataSource.connection.use { competitor ->
            val restoreAutoCommit = competitor.autoCommit
            competitor.autoCommit = false
            var settled = false
            try {
                insertCompetingRow(competitor, target, itemId)
                val startedAt = System.nanoTime()
                val submitted = clients.submit(Callable { postBookmark(target, itemId) })
                val blockedFor = observeBlocking(submitted)
                if (commitCompetitor) competitor.commit() else competitor.rollback()
                settled = true
                val response = awaitResponse(
                    submitted,
                    "${target.urlSegment} forced race (competitor " +
                        (if (commitCompetitor) "committed" else "rolled back") + ")",
                )
                ForcedRace(
                    response = response,
                    blocked = blockedFor >= BLOCK_OBSERVATION_MILLIS,
                    blockedForMillis = blockedFor,
                    elapsedMillis = (System.nanoTime() - startedAt) / NANOS_PER_MILLI,
                )
            } finally {
                if (!settled) {
                    // The body threw before the competitor was settled. Roll back so the held row
                    // cannot outlive this case as a phantom duplicate for every later round.
                    runCatching { competitor.rollback() }
                }
                runCatching { competitor.autoCommit = restoreAutoCommit }
            }
        }
    }

    /**
     * Inserts the competing row on [competitor]'s open transaction.
     *
     * Two columns, exactly as the module inserts: `id` and `created_at` are database defaults on all
     * three engines (AAP 0.4.2), so supplying them would make this fixture engine-specific for no
     * gain. The identifiers are interpolated from this file's own constants and never from a
     * response, a parameter or any other value that could come from outside -- the two values are
     * bound, not interpolated.
     *
     * Unquoted lowercase identifiers are portable here: PostgreSQL and MySQL fold them to the
     * lowercase names Liquibase created, and H2 folds them to the uppercase names Liquibase created
     * there, so the same statement resolves on all three. Quoting them would break exactly one
     * engine.
     */
    private fun insertCompetingRow(competitor: Connection, target: Target, itemId: Long) {
        val sql = "INSERT INTO ${target.bookmarkTable} (${target.itemIdColumn}, $KEY_USER_ID) VALUES (?, ?)"
        competitor.prepareStatement(sql).use { statement ->
            statement.setLong(1, itemId)
            statement.setLong(2, rastaId)
            statement.executeUpdate()
        }
    }

    /**
     * Waits until [submitted] has been running for [BLOCK_OBSERVATION_MILLIS] ms, or has finished.
     *
     * @return how long the call was observed still running. A value below
     *   [BLOCK_OBSERVATION_MILLIS] means it finished early, which the callers treat as a failure of
     *   the forcing mechanism rather than of the module.
     */
    private fun observeBlocking(submitted: Future<*>): Long {
        var waited = 0L
        while (waited < BLOCK_OBSERVATION_MILLIS) {
            if (submitted.isDone) return waited
            Thread.sleep(BLOCK_POLL_INTERVAL_MILLIS)
            waited += BLOCK_POLL_INTERVAL_MILLIS
        }
        return if (submitted.isDone) waited else BLOCK_OBSERVATION_MILLIS
    }

    // ==============================================================================================
    // Region 8 -- narrowness on a path this fix must not have reached
    // ==============================================================================================

    /**
     * A duplicate ordering element must still fail exactly as it did before.
     *
     * `PUT /api/bookmark/ordering` replaces the caller's ordering rows, and two elements naming the
     * same (type, item) violate `unique_bookmark_user_id_type_item_id`
     * (`resources/migrations/initialization/metabase_postgres.sql:2422-2426`). That is an
     * integrity-constraint violation in the same module, in the same JVM, of the same SQLSTATE class
     * the create path now translates -- and it must NOT be translated, because AAP 0.7.2 requires
     * the ordering replacement and its failure mode to stay exactly as the retained implementation
     * has them. It is the clearest available evidence that the F9-1 translation is scoped to
     * `BookmarkRepository.create` and did not become a module-wide rule.
     *
     * Two assertions, and the first is the one that is really about F9-1: the response must not be
     * the duplicate-create contract. The second pins the retained status.
     */
    @Test
    @DisplayName("F9-1 narrowness: a duplicate ordering element is not translated into the create's 400")
    fun aDuplicateOrderingElementIsNotTranslated() {
        val cardTarget = targets.first { it.urlSegment == SEGMENT_CARD }
        val itemId = itemIdOf(cardTarget)
        try {
            val element = clojureMap(
                keyword(KEY_TYPE) to SEGMENT_CARD,
                keyword(KEY_ITEM_ID) to itemId,
            )
            val response = putOrdering(
                clojureMap(keyword(ORDERING_BODY_KEY) to clojureVector(element, element)),
            )
            val bodyText = response.body as? String
            assertTrue(
                !(response.status == HTTP_DUPLICATE && bodyText == DUPLICATE_MESSAGE),
                "The ordering endpoint answered the CREATE path's duplicate contract " +
                    "($HTTP_DUPLICATE '$DUPLICATE_MESSAGE'), so the F9-1 translation has leaked out of " +
                    "`BookmarkRepository.create` into the ordering replacement. It must be scoped to the " +
                    "create path.",
            )
            assertEquals(
                HTTP_UNEXPECTED_FAILURE,
                response.status,
                "AAP 0.7.2 requires the ordering replacement to keep the retained implementation's " +
                    "behaviour, including the unexpected-failure response a duplicate element produces. " +
                    "It answered ${response.status} with ${describe(response.body)}.",
            )
            recordEvidence(
                "narrowness: duplicate ordering element answered ${response.status} " +
                    "(untranslated, as AAP 0.7.2 requires), ordering rows left: " +
                    orderingRowCount() + ", body: " + describe(response.body),
            )
        } finally {
            sweepBookmarkRows()
        }
    }

    // ==============================================================================================
    // Region 8b -- Issue 6: a refused ordering replacement leaves the caller with NO ordering rows
    // ==============================================================================================

    /**
     * QA Issue 6: an `item_id` too wide for the column must still leave the DELETE committed.
     *
     * ## What diverged, and what did not
     *
     * `PUT /api/bookmark/ordering` with `item_id` = 2^63 - 1 is a valid request as far as the retained
     * schema is concerned: `BookmarkOrderings` constrains each element's `item_id` with
     * `ms/PositiveInt`, which is `pos-int?`, and every positive `Long` satisfies it
     * (`src/metabase/bookmarks/api.clj:19-23`). So the value reaches the write path on both
     * implementations, and both answer the same sanitized `500` -- QA measured that agreement, and it
     * is asserted below so a change to the response cannot hide behind this case.
     *
     * What diverged was the row the caller was left with. `save-ordering!` issues `t2/delete!` and
     * then `t2/insert!` as two independent statements with no surrounding transaction
     * (`src/metabase/bookmarks/models/bookmark.clj:180-187`), so the retained leg COMMITS the delete
     * and then fails inside the driver on the insert: zero ordering rows afterwards. The ported
     * implementation narrowed every submitted `item_id` to `Int` *before* opening the delete's
     * transaction, so the width check raised first and the caller's previous ordering survived intact.
     * Same response, different database. AAP 0.7.2 requires the two to be indistinguishable, so the
     * width check now runs after the delete has committed and before any `INSERT` is issued.
     *
     * ## Why the assertion is what it is
     *
     * Three steps, and the first is not decoration. A seed ordering is written through the endpoint
     * itself and its row is counted, because "zero rows afterwards" is satisfied trivially by a user
     * who had none to begin with -- this case has to start from a non-zero count for the final count
     * to mean anything. The refused replacement then names a DIFFERENT `type` from the seed, so the
     * row it would write could not collide with the seed row on
     * `unique_bookmark_user_id_type_item_id`: the only reason it fails is the width of the id.
     *
     * The count is read with `metabase.app-db.core/query` outside any transaction of the module's, so
     * it sees committed state only -- which is the whole question. Reading it through
     * `GET /api/bookmark` instead would not answer it: an ordering row that joins to no item is simply
     * absent from that response, so an empty list and a surviving row are indistinguishable there.
     *
     * Cleanup sweeps in a `finally`, because a surviving ordering row would silently reorder every
     * later list assertion in this JVM.
     */
    @Test
    @DisplayName("Issue 6: an over-wide ordering item_id leaves the caller's DELETE committed and no rows behind")
    fun anOverWideOrderingItemIdStillCommitsTheDelete() {
        val cardTarget = targets.first { it.urlSegment == SEGMENT_CARD }
        val dashboardTarget = targets.first { it.urlSegment == SEGMENT_DASHBOARD }
        try {
            // 1. A valid ordering, written through the endpoint under test, so the starting state is
            //    the endpoint's own and not something inserted around it.
            val seeded = putOrdering(
                clojureMap(
                    keyword(ORDERING_BODY_KEY) to clojureVector(
                        clojureMap(
                            keyword(KEY_TYPE) to SEGMENT_CARD,
                            keyword(KEY_ITEM_ID) to itemIdOf(cardTarget),
                        ),
                    ),
                ),
            )
            assertEquals(
                HTTP_NO_CONTENT,
                seeded.status,
                "The seed replacement must be accepted; without it there is no prior ordering for the " +
                    "refused replacement to have to delete. It answered ${seeded.status} with " +
                    describe(seeded.body) + ".",
            )
            assertEquals(
                1,
                orderingRowCount(),
                "Exactly one committed `$TABLE_BOOKMARK_ORDERING` row must exist before the refused " +
                    "replacement, or the final count below is satisfied vacuously.",
            )

            // 2. The refused replacement. A `dashboard` element, so a collision with the seeded `card`
            //    row on `unique_bookmark_user_id_type_item_id` cannot be what fails it.
            val refused = putOrdering(
                clojureMap(
                    keyword(ORDERING_BODY_KEY) to clojureVector(
                        clojureMap(
                            keyword(KEY_TYPE) to SEGMENT_DASHBOARD,
                            keyword(KEY_ITEM_ID) to ITEM_ID_BEYOND_INT_COLUMN,
                        ),
                    ),
                ),
            )
            assertEquals(
                HTTP_UNEXPECTED_FAILURE,
                refused.status,
                "An `item_id` of $ITEM_ID_BEYOND_INT_COLUMN passes `ms/PositiveInt` and cannot be stored, " +
                    "so both implementations answer the sanitized unexpected-failure response. It " +
                    "answered ${refused.status} with ${describe(refused.body)}.",
            )
            assertEquals(
                SANITIZED_MESSAGE_TEXT,
                valueAt(refused.body, keyword(RESPONSE_KEY_MESSAGE)),
                "The response contract is unchanged by this fix: the refusal is still the sanitized " +
                    "envelope, not a new error body. Body: ${describe(refused.body)}.",
            )
            assertNotNull(
                valueAt(refused.body, keyword(RESPONSE_KEY_ERROR_ID)),
                "And it still carries the correlation id an operator needs to find the protected record.",
            )

            // 3. The measurement. The retained leg commits its DELETE and then fails on the INSERT, so
            //    the caller is left with nothing; the ported leg must reach the same end state.
            val remaining = orderingRowCount()
            assertEquals(
                0,
                remaining,
                "QA Issue 6: the refused replacement must leave NO `$TABLE_BOOKMARK_ORDERING` row for the " +
                    "caller. The retained implementation commits `t2/delete!` before `t2/insert!` fails " +
                    "(`src/metabase/bookmarks/models/bookmark.clj:180-187`), so it ends on zero rows; " +
                    "$remaining row(s) survived here, which means the width check ran before the delete " +
                    "and the caller's previous ordering was preserved instead. AAP 0.7.2 requires the " +
                    "two implementations to be indistinguishable, response AND database.",
            )
            recordEvidence(
                "Issue 6: seeded 1 ordering row, then PUT item_id=$ITEM_ID_BEYOND_INT_COLUMN -> " +
                    "${refused.status} ${describe(refused.body)}; ordering rows left: $remaining " +
                    "(retained baseline: 0, delete committed before the insert failed)",
            )
        } finally {
            sweepBookmarkRows()
        }
    }

    /**
     * How many committed `bookmark_ordering` rows the caller has.
     *
     * Evidence for the narrowness case above, and the ASSERTION of the Issue 6 case: `SELECT id` and a
     * Kotlin `size` rather than `SELECT count(*)`, for the same reason [bookmarkRowCount] gives -- the
     * alias a count would arrive under differs in case between the engines. Issued outside any
     * transaction of the module's, so it sees committed state only.
     */
    private fun orderingRowCount(): Int {
        val rows = queryFn.invoke(
            clojureMap(
                keyword(HONEY_SELECT) to clojureVector(keyword(KEY_ID)),
                keyword(HONEY_FROM) to clojureVector(keyword(TABLE_BOOKMARK_ORDERING)),
                keyword(HONEY_WHERE) to clojureVector(keyword(HONEY_EQUALS), keyword(KEY_USER_ID), rastaId),
            ),
        ) as? Collection<*>
            ?: fail("`$APP_DB_CORE_NS/$QUERY_VAR` did not return a collection of rows for $TABLE_BOOKMARK_ORDERING.")
        return rows.size
    }

    // ==============================================================================================
    // Region 9 -- evidence
    //
    // Every measured outcome is printed AND written to the task's artifacts directory. Printed
    // because `showStandardStreams = true` puts it in the build log, where the human reading a green
    // run can see what was actually observed rather than only that nothing failed; written because a
    // CI run keeps the artifacts directory alongside the JUnit XML. Nothing asserts on either, so a
    // missing artifacts directory cannot fail a run.
    // ==============================================================================================

    private val evidence: MutableList<String> = mutableListOf()

    /** Records one measured fact, in order, and echoes it to the build log. */
    private fun recordEvidence(line: String) {
        synchronized(evidence) { evidence += line }
        println("[F9-1] $line")
    }

    /** Writes the accumulated evidence beside the other verification artifacts. */
    private fun writeEvidenceFile() {
        val configured = System.getProperty(ARTIFACTS_DIR_PROPERTY)?.trim()?.takeIf(String::isNotEmpty)
        val directory = File(configured ?: System.getProperty("java.io.tmpdir"))
        runCatching {
            directory.mkdirs()
            File(directory, "$EVIDENCE_FILE_PREFIX-$engine.md")
                .writeText(synchronized(evidence) { evidence.joinToString("\n", postfix = "\n") })
        }.onFailure { failure ->
            // Evidence is a record, not an assertion: losing the file must not turn a green run red.
            println("[F9-1] could not write the evidence file to $directory: ${failure.message}")
        }
    }

    // ==============================================================================================
    // Region 10 -- constants
    // ==============================================================================================

    private companion object {

        // ---- Clojure namespaces and vars ----------------------------------------
        const val CLOJURE_CORE_NS = "clojure.core"
        const val TOUCAN_NS = "toucan2.core"
        const val WITH_TEMP_NS = "toucan2.tools.with-temp"
        const val APP_DB_CORE_NS = "metabase.app-db.core"
        const val TEST_NS = "metabase.test"
        const val TEST_UTIL_NS = "metabase.test.util"
        const val TEST_INITIALIZE_NS = "metabase.test.initialize"

        const val APPLY_VAR = "apply"
        const val HASH_MAP_VAR = "hash-map"
        const val VECTOR_VAR = "vector"
        const val GET_VAR = "get"
        const val MERGE_VAR = "merge"
        const val WITH_TEMP_DEFAULTS_VAR = "with-temp-defaults"
        const val INSERT_RETURNING_INSTANCES_VAR = "insert-returning-instances!"
        const val DELETE_VAR = "delete!"
        const val QUERY_VAR = "query"
        const val DB_TYPE_VAR = "db-type"
        const val USER_HTTP_REQUEST_FULL_VAR = "user-http-request-full-response"
        const val USER_TO_ID_VAR = "user->id"
        const val INITIALIZE_IF_NEEDED_VAR = "initialize-if-needed!"

        const val MODEL_KEYWORD_NS = "model"

        // ---- harness ------------------------------------------------------------
        const val INITIALIZE_STEP_DB = "db"
        const val INITIALIZE_STEP_TEST_USERS = "test-users"
        const val INITIALIZE_STEP_WEB_SERVER = "web-server"
        const val TEST_USER_RASTA = "rasta"

        // ---- the endpoints and the route guard ----------------------------------
        const val BOOKMARK_ENDPOINT = "bookmark"
        const val ORDERING_SEGMENT = "ordering"
        const val ROUTE_PREFIX = "/bookmark"
        const val BOOKMARKS_IMPL_PROPERTY = "mb.bookmarks.impl"
        const val ROLLBACK_IMPL_CLOJURE = "clojure"
        const val ARTIFACTS_DIR_PROPERTY = "mb.backend.verification.artifacts.dir"
        const val EVIDENCE_FILE_PREFIX = "bookmarks-concurrent-create"
        const val HTTP_METHOD_POST = "post"
        const val HTTP_METHOD_PUT = "put"
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val RESPONSE_KEY_STATUS = "status"
        const val RESPONSE_KEY_BODY = "body"
        const val RESPONSE_KEY_HEADERS = "headers"

        /** The two members of the sanitized error envelope `RingEntryPoint.errorBoundary` emits. */
        const val RESPONSE_KEY_MESSAGE = "message"
        const val RESPONSE_KEY_ERROR_ID = "error_id"

        /**
         * The text of that envelope's `message`.
         *
         * A local literal rather than a reference to `metabase.compat.RingEntryPoint`'s own private
         * constant, for the reason [INTEGRITY_VIOLATION_CLASS] gives: a test that read the expected
         * value out of the code under test would agree with it by construction.
         */
        const val SANITIZED_MESSAGE_TEXT = "Something went wrong"

        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_DUPLICATE = 400
        const val HTTP_UNEXPECTED_FAILURE = 500

        /**
         * An `item_id` that satisfies `ms/PositiveInt` and cannot be stored — QA Issue 6's input.
         *
         * `bookmark_ordering.item_id` is a 32-bit `integer` on all three supported engines, while the
         * request schema's only numeric constraint is `pos-int?`
         * (`src/metabase/bookmarks/api.clj:19-23`), so `Long.MAX_VALUE` is accepted by validation and
         * refused by the column. The widest such value is used deliberately: it cannot be mistaken for
         * a plausible id by any layer, and it is the exact value QA submitted.
         */
        const val ITEM_ID_BEYOND_INT_COLUMN: Long = Long.MAX_VALUE

        /** The unquoted literal of `src/metabase/bookmarks/api.clj:57`. */
        const val DUPLICATE_MESSAGE = "Bookmark already exists"

        /** Its length in UTF-8 octets, as QA measured the plain-text body. */
        const val DUPLICATE_MESSAGE_BYTES = 23

        // ---- the five targets ---------------------------------------------------
        const val SEGMENT_CARD = "card"
        const val SEGMENT_DASHBOARD = "dashboard"
        const val SEGMENT_COLLECTION = "collection"
        const val SEGMENT_DOCUMENT = "document"
        const val SEGMENT_EXPLORATION = "exploration"

        const val MODEL_CARD = "Card"
        const val MODEL_DASHBOARD = "Dashboard"
        const val MODEL_COLLECTION = "Collection"
        const val MODEL_DOCUMENT = "Document"
        const val MODEL_EXPLORATION = "Exploration"

        const val TABLE_CARD_BOOKMARK = "card_bookmark"
        const val TABLE_DASHBOARD_BOOKMARK = "dashboard_bookmark"
        const val TABLE_COLLECTION_BOOKMARK = "collection_bookmark"
        const val TABLE_DOCUMENT_BOOKMARK = "document_bookmark"
        const val TABLE_EXPLORATION_BOOKMARK = "exploration_bookmark"
        const val TABLE_BOOKMARK_ORDERING = "bookmark_ordering"

        /** All six bookmark-owned tables (`models/bookmark.clj:13-18`), for the sweep. */
        val ALL_BOOKMARK_TABLES: List<String> = listOf(
            TABLE_CARD_BOOKMARK,
            TABLE_DASHBOARD_BOOKMARK,
            TABLE_COLLECTION_BOOKMARK,
            TABLE_DOCUMENT_BOOKMARK,
            TABLE_EXPLORATION_BOOKMARK,
            TABLE_BOOKMARK_ORDERING,
        )

        // ---- column and body keys -----------------------------------------------
        const val KEY_ID = "id"
        const val KEY_NAME = "name"
        const val KEY_TYPE = "type"
        const val KEY_ITEM_ID = "item_id"
        const val KEY_USER_ID = "user_id"
        const val KEY_COLLECTION_ID = "collection_id"
        const val KEY_CARD_ID = "card_id"
        const val KEY_DASHBOARD_ID = "dashboard_id"
        const val KEY_DOCUMENT_ID = "document_id"
        const val KEY_EXPLORATION_ID = "exploration_id"
        const val ORDERING_BODY_KEY = "orderings"

        // ---- Honey SQL ----------------------------------------------------------
        const val HONEY_SELECT = "select"
        const val HONEY_FROM = "from"
        const val HONEY_WHERE = "where"
        const val HONEY_DELETE_FROM = "delete-from"
        const val HONEY_AND = "and"
        const val HONEY_EQUALS = "="

        // ---- measurement parameters ---------------------------------------------

        /**
         * Concurrent rounds per target: 50 rounds across the five tables.
         *
         * Ten is the floor QA set for this finding, and it is a floor rather than a target because
         * which of the two duplicate mechanisms a round takes is genuinely non-deterministic --
         * QA measured the INSERT being reached in 6 of 10 PostgreSQL rounds and this file's own H2
         * measurement put it at 17 of 20. Ten rounds per table therefore exercise both mechanisms
         * with room to spare, and the forced cases above remove the question entirely.
         */
        const val ROUNDS_PER_TARGET = 10

        /** Two callers, because the finding is about two. */
        const val RACING_CALLERS = 2

        /** How long a client call may take before it is a hang rather than slowness. */
        const val REQUEST_TIMEOUT_SECONDS = 120L

        /** How long a caller may wait at the barrier for its partner. */
        const val BARRIER_TIMEOUT_SECONDS = 60L

        /**
         * How long the forced-race request must be observed still running.
         *
         * A whole second, deliberately: a warm create answers in tens of milliseconds, so a second
         * of waiting is the INSERT waiting on the competitor's index entry and not scheduling
         * noise. Well inside every engine's lock timeout -- 60 s on H2 by Metabase's own
         * configuration, 50 s on MySQL, unbounded on PostgreSQL -- so the wait cannot itself become
         * the failure being measured.
         */
        const val BLOCK_OBSERVATION_MILLIS = 1_000L

        /** Polling granularity while observing the block. */
        const val BLOCK_POLL_INTERVAL_MILLIS = 25L

        const val NANOS_PER_MILLI = 1_000_000L

        /**
         * SQLSTATE class of `integrity_constraint_violation`, restated here as the value the ENGINE
         * is asserted to emit.
         *
         * Deliberately a local literal rather than a reference to
         * `metabase.bookmarks.db.SqlIntegrityViolations`: that class lives inside the shaded module
         * artifact behind a child-first classloader and is not on this task's compile classpath, and
         * a test that read the expected value out of the code under test would agree with it by
         * construction.
         */
        const val INTEGRITY_VIOLATION_CLASS = "23"

        /** Fixture naming, so a leaked row is attributable to this class on sight. */
        const val FIXTURE_TOKEN_PREFIX = "mb-f9-1-"
        const val TOKEN_LENGTH = 8

        /** Longest value rendered into a failure message, so a huge body cannot bury the reason. */
        const val MAX_DESCRIBED_LENGTH = 300
    }
}
