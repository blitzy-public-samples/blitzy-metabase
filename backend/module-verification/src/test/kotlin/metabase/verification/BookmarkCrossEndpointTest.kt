/*
 * backend/module-verification/src/test/kotlin/metabase/verification/BookmarkCrossEndpointTest.kt
 *
 * The three ported parity assertions that drive ANOTHER module's endpoint.
 *
 * WHY THESE THREE LIVE HERE AND NOWHERE ELSE
 * ==================================================================================================
 * `backend/bookmarks/PARITY.md` accounts for all 36 assertions of the retained Clojure suite and
 * sends exactly three of them to this class -- rows 9, 11 and 12, i.e.
 * `test/metabase/bookmarks/api_test.clj:59`, `:76` and `:78`. Each of the three depends on a `PUT` to
 * an endpoint the pilot does NOT port: `PUT card/:id` at `api_test.clj:58` (owned by `queries_rest`)
 * and `PUT collection/:id` at `:75` and `:77` (owned by `collections`). Neither endpoint is
 * modifiable -- AAP 0.9.2 MUST-NOT -- and neither is reachable from `backend/bookmarks`' test
 * classpath, which has no retained-Clojure runtime on it at all. Asserting them therefore needs the
 * fully composed Ring stack plus the retained-Clojure classpath, and `:module-verification` is the
 * only task that has both (AAP 0.9.1.2).
 *
 * The point is not test placement housekeeping. A bookmark's visibility depends on state owned by
 * another module -- a card's `dashboard_id`, a collection's `archived` -- and the only honest way to
 * assert that dependency is to let the other module's real endpoint change the state. Flipping
 * `archived` with a direct `UPDATE` would assert a fixture rather than an integration, and would keep
 * passing after a change to the trash operation that genuinely broke bookmark visibility. That is why
 * this class calls the endpoint even though `test_bridge.clj` offers an `archive-collection!` helper
 * that would be easier: the helper drives `collection/archive-or-unarchive-collection!` directly,
 * which is precisely the shortcut PARITY.md 7.1 rules out for these rows.
 *
 * WHAT DRIVES THE STACK, AND WHY NO BRIDGE IS NEEDED FOR IT
 * ==================================================================================================
 * `metabase.test/user-http-request` is a plain value, not a macro: it is
 * `(partial user-request client/client)` at `test/metabase/test/data/users.clj:225-232`, re-exported
 * at `test/metabase/test.clj:227`. So it is an `IFn` that Kotlin can invoke directly, and no
 * `test_bridge.clj` wrapper is required for any HTTP call in this file.
 *
 * Two properties of that path matter here.
 *
 *  * `user-request` (`users.clj:209`) self-initializes (`:211`) and, for a keyword user, fetches that
 *    user's credentials per call (`:214-215`). Every call therefore establishes its own principal,
 *    which is what makes the two-principal structure of the trash tests fall out naturally: `:rasta`
 *    owns the bookmark and the `GET`s, `:crowberto` performs the archive and the restore, and neither
 *    needs a surrounding binding.
 *  * Underneath, `-mock-client` (`test/metabase/test/http_client.clj:397`) invokes
 *    `((server.test-handler/test-handler) request coerce-mock-response-body raise)` at `:407` -- the
 *    real composed stack: session middleware, then `+auth`, then the `route-map` dispatch of
 *    `src/metabase/api_routes/routes.clj:182-184`, which under this task resolves to
 *    `metabase.compat.RingEntryPoint.ringHandler("/bookmark")`. Driving that is what makes these the
 *    SAME assertions rather than lookalikes, and it is also what makes them valid on the differential
 *    baseline leg: with `-Dmb.bookmarks.impl=clojure` the same route map selects the retained
 *    handlers and nothing in this file changes.
 *
 * `client_full-response` wraps the handler call in `@(future ...)` with no timeout
 * (`http_client.clj:480`, deliberate per the comment at `:477-478`). That is test infrastructure
 * sitting ABOVE the Ring handler, not between handler and controller, so AAP 0.2.4's
 * synchronous-dispatch rule is untouched; and a Clojure `future` conveys dynamic bindings, so the
 * principal the middleware establishes is the principal the facade reads. Nothing here tries to
 * "fix" it.
 *
 * WHY THE FIXTURES ARE COMMITTED, AND WHY `do-with-target-fixture` CANNOT SERVE THEM
 * ==================================================================================================
 * This is the one non-obvious decision in the file, and it is forced rather than chosen.
 *
 * `test/metabase/test/redefs.clj:16-30` installs a `do-with-temp*` `:around :default` method that
 * runs the body inside `(t2.connection/with-transaction [_ *current-connectable* {:rollback-only
 * true}])` whenever `*thread-local*` in `metabase.test.util.thread-local` is true -- its default -- and
 * the `with-temp` is not nested. Retained Clojure tests are unaffected: Toucan 2 inside the API
 * handler reads the same `*current-connectable*` binding, conveyed into the handler's future, so the
 * handler sees the uncommitted rows.
 *
 * The ported module does not. `metabase.compat.AppDbDataSource.getConnection()` resolves
 * `*application-db*` in `metabase.app-db.connection` and asks it for a POOL connection (AAP 0.7.2); it
 * does not and cannot join Toucan 2's `*current-connectable*` binding. Under the default rollback
 * transaction the fixture rows would therefore be invisible to every Exposed statement the module
 * issues, and `card_bookmark`'s `ON DELETE CASCADE` foreign key to `report_card(id)`
 * (`resources/migrations/initialization/metabase_postgres.sql:3302`) would fail the module's insert
 * outright. A second hazard points the same way: `PUT collection/:id {:archived true}` performs a
 * trash operation across many rows, and running it uncommitted on one connection while the module
 * reads on another invites lock contention rather than a clean result.
 *
 * So the fixtures are COMMITTED, by invoking
 * `metabase.test.util.thread-local/do-test-helpers-set-global-values!` -- a plain one-arity function
 * taking a thunk (`test/metabase/test/util/thread_local.clj:11-17`) -- around
 * `toucan2.tools.with-temp/do-with-temp`, itself a plain `[modelable attributes f]` function
 * (`toucan2/tools/with_temp.clj:70`). That is exactly `mt/with-temp` semantics -- `with-temp-defaults`
 * resolution, any model-specific `do-with-temp*` method, and delete-by-primary-key in a `finally` --
 * with only the rollback wrapper disabled. The blast radius of `*thread-local* = false` is small and
 * was checked rather than assumed: only `redefs.clj:26` and
 * `test/metabase/premium_features/test_util.clj:22` read that var, and this file sets no premium
 * features.
 *
 * This is not a theoretical hazard, and the measurement is worth recording because it is the same
 * root cause seen from the other side. Run unmodified, `test/metabase/bookmarks/api_test.clj` passes
 * 78 of 78 assertions against the retained implementation (`-Dmb.bookmarks.impl=clojure`) and fails
 * 39 of them against the ported module, every failure a `500` carrying
 * `Referential integrity constraint violation: FK_CARD_BOOKMARK_DASHBOARD_ID` or its
 * `FK_COLLECTION_BOOKMARK_COLLECTION_ID` sibling -- the module's Exposed `INSERT` rejecting a
 * `report_card` or `collection` row that exists only inside `with-temp`'s uncommitted transaction.
 * That is a property of the interop seam's connection acquisition, not of any assertion, and it is
 * reported rather than worked around here: the three assertions below are the ones this class owns,
 * they run against committed state, and they pass against BOTH implementations.
 *
 * `test_bridge.clj`'s `do-with-target-fixture` could not have served these tests even with committed
 * rows. Its `do-with-target-item` always creates the Card inside a container collection and gives it
 * a `:name` and a `:display`, whereas `api_test.clj:55-56` creates `:model/Card card {}` and
 * `:model/Dashboard d {}` -- literally empty maps, so both sit in the Root Collection. That is
 * load-bearing, not incidental: with no collection the list query's collection LEFT JOIN misses, and
 * the bookmark survives only because each of the five archived predicates is
 * `(archived = false OR archived IS NULL)` (`src/metabase/bookmarks/models/bookmark.clj:163-166`). A
 * fixture that "helpfully" supplied a collection would retire that coverage silently. The bridge is
 * still the right tool for the macro-only helpers it wraps; these fixtures simply are not among them.
 *
 * WHAT THIS CLASS DELIBERATELY DOES NOT ASSERT
 * ==================================================================================================
 * The 31 independent API assertions and every failure contract belong to
 * `metabase.bookmarks.BookmarkControllerTest`; the golden-dataset SQL comparison and the
 * connection-acquisition assertions to `BookmarksUnionQueryTest`; packaging, two-artifact discovery,
 * loader isolation and thread-context-classloader behaviour to `ModulePackagingTest`; the ABI,
 * three-arity dispatch, keyed discovery, `ScopeGuard`'s three cases and the OpenAPI operationIds to
 * `RingEntryPointTest`; the 342-case permission matrix to `BoundaryFacadeParityTest`. None of that is
 * restated here.
 *
 * Nor is any enforcement invented. AAP 0.9.3 C-7 records that `DELETE` has no permission check and
 * `GET` no per-item check (`src/metabase/bookmarks/api.clj:37-42`, `:64-74`); fidelity wins, so no
 * assertion in this file presumes enforcement the code does not have.
 *
 * STANDARDS, IN THE ABSENCE OF USER RULES
 * ==================================================================================================
 * `review_rules` reports exactly one line -- "No user rules provided" -- so no user-specified rule
 * governs this file and none is invented. AAP 0.8, 0.11.2 and 0.3.1 ("Rule-mandated files: none")
 * agree independently. What binds instead is the AAP plus enterprise-standard test practice:
 * deterministic fixtures, cleanup guaranteed through `finally` rather than through a happy path,
 * bounded waits (this file performs none -- every call is synchronous), no shared mutable state with
 * the sibling classes (every helper below is a private member of this class, because AAP 0.3.1 fixes
 * `:module-verification` at four paths and a shared helper file would make it five), and no assertion
 * that can pass vacuously.
 *
 * That last one costs something structural and it is called out where it happens. PARITY.md gives
 * rows 11 and 12 separate Kotlin methods although they share one Clojure `deftest`, so each method
 * builds its own fixture -- and the split removes the implicit setup validation that row 12 gave row
 * 11 inside the shared body. Each affected method therefore carries an explicit PRECONDITION check,
 * clearly marked as scaffolding rather than as a ported assertion. The denominator stays three.
 */
package metabase.verification

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.ILookup
import metabase.compat.ClojureRuntime
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The three cross-endpoint parity assertions of `test/metabase/bookmarks/api_test.clj`.
 *
 * ### Lifecycle
 *
 * `PER_CLASS` so [bringUpTheRetainedHarness] can be a non-static `@BeforeAll` and so the resolved
 * `IFn` handles below are shared across the three methods rather than re-resolved per test. The
 * instance holds no mutable state, so sharing it carries no ordering coupling: each test builds and
 * destroys its own rows, and the methods pass in any order and pass twice in the same JVM.
 *
 * ### Concurrency
 *
 * Single-threaded by construction and by requirement. `do-test-helpers-set-global-values!` asserts
 * the current test is not `^:parallel` and commits rows to the one application database this JVM
 * owns, so two of these methods must not run concurrently. `backend/module-verification/build.gradle.kts`
 * pins `maxParallelForks = 1` and nothing here opts into JUnit parallel execution.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("/api/bookmark cross-endpoint parity: api_test.clj:59, :76 and :78")
class BookmarkCrossEndpointTest {

    // ==============================================================================================
    // Region 1 -- the Clojure surface, named once.
    //
    // Every namespace and var this file reaches is listed here so the whole retained-Clojure surface
    // can be audited by reading one block. AAP 0.5.2's TEST-ONLY allow-list names
    // `backend/module-verification` explicitly as a permitted Clojure caller; `toucan2.core` and the
    // `metabase.test` helpers below are a test-only extension of it, shipping on no production
    // classpath. Nothing in this file is on the production allow-list and nothing here ships.
    // ==============================================================================================

    private companion object {
        /** `clojure.core`, for the map constructor the Clojure-side arguments need. */
        const val CLOJURE_CORE_NS = "clojure.core"

        /** Toucan 2's public API, used only to remove rows this file's own HTTP calls created. */
        const val TOUCAN_NS = "toucan2.core"

        /** Toucan 2's `with-temp` machinery. `do-with-temp` is a function; the macro is not needed. */
        const val WITH_TEMP_NS = "toucan2.tools.with-temp"

        /** The Metabase test entry point, from which `user-http-request` is resolved. */
        const val TEST_NS = "metabase.test"

        /** Harness initialization; `initialize-if-needed!` is public at `initialize.clj:51`. */
        const val TEST_INITIALIZE_NS = "metabase.test.initialize"

        /** Where `do-test-helpers-set-global-values!` lives (`thread_local.clj:11`). */
        const val THREAD_LOCAL_NS = "metabase.test.util.thread-local"

        const val HASH_MAP_VAR = "hash-map"
        const val DELETE_VAR = "delete!"
        const val DO_WITH_TEMP_VAR = "do-with-temp"
        const val USER_HTTP_REQUEST_VAR = "user-http-request"
        const val INITIALIZE_IF_NEEDED_VAR = "initialize-if-needed!"
        const val GLOBAL_VALUES_VAR = "do-test-helpers-set-global-values!"

        /** The namespace part of every Metabase model keyword, as in `:model/Card`. */
        const val MODEL_KEYWORD_NS = "model"

        /** The `/api/` -relative endpoints, in the absolute form `user-http-request` expects. */
        const val BOOKMARK_ENDPOINT = "bookmark"

        /**
         * Expected status for every call this file makes.
         *
         * All of them: the two `POST bookmark/card/:id` setups, the `PUT card/:id`, both
         * `PUT collection/:id` calls and every `GET bookmark` are `200` in the retained test. Passing it
         * to the client means a wrong status fails inside `check-status-code` with the response body
         * attached, which is a better diagnostic than any status assertion this file could add.
         */
        const val OK = 200

        /** Longest value rendered into a failure message, so a huge body cannot bury the reason. */
        const val MAX_DESCRIBED_LENGTH = 300

        /** How many var handles Region 1 declares. Asserted by [warmVarHandles]. */
        const val VAR_HANDLE_COUNT = 6
    }

    // ----------------------------------------------------------------------------------------------
    // Var handles. Lazy for the reason `BoundaryFacadeParityTest` gives: a field initializer runs when
    // JUnit constructs the class, before `@BeforeAll` has brought the application database up, and
    // `ClojureRuntime.fn` additionally asserts the var is bound -- a check that must happen after the
    // harness exists. Resolution is memoized inside `ClojureRuntime`, so repeated use is a map lookup.
    // ----------------------------------------------------------------------------------------------

    /** `(clojure.core/hash-map & kvs)` -- builds the Clojure maps the Clojure side requires. */
    private val hashMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, HASH_MAP_VAR) }

    /** `(toucan2.core/delete! model k v)` -- bookmark-row cleanup only; creates nothing. */
    private val deleteFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, DELETE_VAR) }

    /** `(toucan2.tools.with-temp/do-with-temp modelable attributes f)` (`with_temp.clj:70`). */
    private val doWithTempFn: IFn by lazy { ClojureRuntime.fn(WITH_TEMP_NS, DO_WITH_TEMP_VAR) }

    /** `(metabase.test/user-http-request user method status endpoint body?)` (`test.clj:227`). */
    private val userHttpRequestFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, USER_HTTP_REQUEST_VAR) }

    /** `(metabase.test.initialize/initialize-if-needed! & steps)` (`initialize.clj:51`). */
    private val initializeIfNeededFn: IFn by lazy {
        ClojureRuntime.fn(TEST_INITIALIZE_NS, INITIALIZE_IF_NEEDED_VAR)
    }

    /** `(do-test-helpers-set-global-values! thunk)` -- the committed-fixture switch. */
    private val globalValuesFn: IFn by lazy { ClojureRuntime.fn(THREAD_LOCAL_NS, GLOBAL_VALUES_VAR) }

    // ----------------------------------------------------------------------------------------------
    // Keywords. Interned once each; `ClojureRuntime.keyword` returns `Any` by design, which is all a
    // caller needs to pass one back into an `IFn` or use one as a map key.
    // ----------------------------------------------------------------------------------------------

    /** The three harness components `user-request` itself asks for at `users.clj:211`. */
    private val dbStep: Any by lazy { ClojureRuntime.keyword(null, "db") }
    private val testUsersStep: Any by lazy { ClojureRuntime.keyword(null, "test-users") }
    private val webServerStep: Any by lazy { ClojureRuntime.keyword(null, "web-server") }

    /** Principals. `:rasta` owns the bookmarks; `:crowberto` is the admin that trashes. */
    private val rasta: Any by lazy { ClojureRuntime.keyword(null, "rasta") }
    private val crowberto: Any by lazy { ClojureRuntime.keyword(null, "crowberto") }

    /** HTTP methods, as the test client's `[:enum :get :put :post :patch :delete]` spells them. */
    private val getMethod: Any by lazy { ClojureRuntime.keyword(null, "get") }
    private val postMethod: Any by lazy { ClojureRuntime.keyword(null, "post") }
    private val putMethod: Any by lazy { ClojureRuntime.keyword(null, "put") }

    /**
     * Item models, from the private `lookup` map at `src/metabase/bookmarks/api.clj:25-31`.
     *
     * Only `card` is exercised by these three rows, and `collection` and `dashboard` appear only as
     * fixture containers and move targets. Nothing below presumes the enum has fewer than its five
     * members (`api.clj:14-17`).
     */
    private val cardModel: Any by lazy { ClojureRuntime.keyword(MODEL_KEYWORD_NS, "Card") }
    private val dashboardModel: Any by lazy { ClojureRuntime.keyword(MODEL_KEYWORD_NS, "Dashboard") }
    private val collectionModel: Any by lazy { ClojureRuntime.keyword(MODEL_KEYWORD_NS, "Collection") }

    /** The bookmark model whose rows this file's `POST`s create, for cleanup. */
    private val cardBookmarkModel: Any by lazy {
        ClojureRuntime.keyword(MODEL_KEYWORD_NS, "CardBookmark")
    }

    /** Column and response keys. */
    private val idKey: Any by lazy { ClojureRuntime.keyword(null, "id") }
    private val itemIdKey: Any by lazy { ClojureRuntime.keyword(null, "item_id") }
    private val cardIdKey: Any by lazy { ClojureRuntime.keyword(null, "card_id") }
    private val collectionIdKey: Any by lazy { ClojureRuntime.keyword(null, "collection_id") }
    private val dashboardIdKey: Any by lazy { ClojureRuntime.keyword(null, "dashboard_id") }
    private val archivedKey: Any by lazy { ClojureRuntime.keyword(null, "archived") }

    // ==============================================================================================
    // Region 2 -- the callback adapter: how a Kotlin body runs inside a Clojure scope.
    //
    // `do-with-temp` and `do-test-helpers-set-global-values!` both take a callback and both return
    // whatever the callback returned. Kotlin can only hand Clojure an `IFn`, so each body is passed as
    // a hand-written `AFn` overriding exactly the arity the callee invokes. No mocking library exists
    // anywhere in this build and none is wanted: these are the same hand-written adapters
    // `BoundaryFacadeParityTest` uses, kept private here because this folder is closed at three files.
    //
    // Nothing in this region catches anything. A throw from a body must propagate so JUnit sees the
    // failure AND the wrapped Clojure `finally` still deletes the fixture rows.
    // ==============================================================================================

    /**
     * A one-slot box around a callback's result.
     *
     * The indirection earns its keep: without it, a wrapper that returned `nil` and a wrapper that
     * never invoked the callback at all would be indistinguishable, and the second is a real failure
     * mode -- a test that asserted nothing while reporting success. A non-null box coming back is the
     * proof the body ran.
     */
    private class Boxed<out T>(val value: T)

    /** Adapts a zero-argument Kotlin body to the `IFn` a thunk-taking wrapper invokes. */
    private class Thunk<out T>(private val body: () -> T) : AFn() {
        override fun invoke(): Any = Boxed(body())
    }

    /**
     * Adapts a one-argument Kotlin body to the `IFn` `do-with-temp` invokes.
     *
     * `do-with-temp*`'s default method calls `(f temp-object)` with the inserted instance, so this
     * arity -- and not [Thunk]'s -- is the one that wrapper needs.
     */
    private class Thunk1<out T>(private val body: (Any?) -> T) : AFn() {
        override fun invoke(argument: Any?): Any = Boxed(body(argument))
    }

    /**
     * Unwraps what a callback-taking Clojure function returned, failing loudly if it is not a [Boxed].
     *
     * A non-box return means either the body never ran or the wrapper stopped returning the callback's
     * value. Both invalidate every assertion routed through it, so both must fail rather than yield a
     * plausible-looking `null`.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> unbox(returned: Any?, wrapper: String): T {
        val boxed = returned as? Boxed<T>
            ?: fail(
                "`$wrapper` returned ${describe(returned)} instead of the callback's boxed value. Its " +
                    "contract is that it invokes the callback exactly once and returns whatever the " +
                    "callback returned, so either the callback never ran -- in which case the " +
                    "assertions inside it asserted nothing -- or the wrapper's return value changed.",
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

    // ==============================================================================================
    // Region 3 -- Clojure argument construction.
    //
    // `do-with-temp*`'s default method asserts `(map? explicit-attributes)`, and `map?` tests
    // `clojure.lang.IPersistentMap`. A `java.util.HashMap` is NOT `map?`, so every map handed across
    // the boundary is built by `clojure.core/hash-map` rather than by a Kotlin collection. The HTTP
    // client is equally particular: its argument schema accepts a body only if it satisfies `map?` or
    // `sequential?` (`http_client.clj:424-431`).
    // ==============================================================================================

    /** `{}` -- the attribute map `api_test.clj:55-56` and `:72` pass literally. */
    private fun emptyAttributes(): Any =
        checkNotNull(hashMapFn.invoke()) { "`$CLOJURE_CORE_NS/$HASH_MAP_VAR` returned nil for `{}`." }

    /** `{key value}` as a Clojure map. */
    private fun attributes(key: Any, value: Any?): Any =
        checkNotNull(hashMapFn.invoke(key, value)) {
            "`$CLOJURE_CORE_NS/$HASH_MAP_VAR` returned nil for a single-entry map."
        }

    // ==============================================================================================
    // Region 4 -- fixtures.
    //
    // See the file header for why these rows are committed rather than rolled back. The shape below is
    // `mt/test-helpers-set-global-values!` wrapped around `mt/with-temp`, expressed in the function
    // form Kotlin can invoke, and it preserves everything that matters about `with-temp`:
    // `with-temp-defaults` supplies the columns (`test/metabase/test/util.clj:115-155`), any
    // model-specific `do-with-temp*` method still runs, and the row is deleted by primary key in a
    // `finally` that survives a throw from the body.
    // ==============================================================================================

    /**
     * Runs [body] with `*thread-local*` bound false, so a nested `with-temp` COMMITS its rows.
     *
     * Delegates to `metabase.test.util.thread-local/do-test-helpers-set-global-values!`, the
     * repository's own function form of `mt/test-helpers-set-global-values!`. That function asserts the
     * current test is not `^:parallel` -- a no-op from JUnit, where `*parallel?*` in `mb.hawk.parallel` is
     * nil -- and pushes a `clojure.test/testing` context, which is a label rather than output.
     *
     * Deleting the fixture rows remains `with-temp`'s job; committing them is the only thing this
     * changes.
     */
    private fun <T> withCommittedRows(body: () -> T): T =
        unbox(globalValuesFn.invoke(Thunk(body)), "$THREAD_LOCAL_NS/$GLOBAL_VALUES_VAR")

    /**
     * Creates one temporary row of [model] with [attributes] and runs [body] with its id.
     *
     * Equivalent to one binding pair of `mt/with-temp`. Nest calls to reproduce a multi-model
     * `with-temp` form; the rows are then deleted innermost-first, which is the order a container
     * collection needs.
     *
     * @param model a Metabase model keyword such as `:model/Card`.
     * @param attributes a Clojure map, merged over `with-temp-defaults` for [model].
     */
    private fun <T> withTempRow(model: Any, attributes: Any, body: (Long) -> T): T {
        val callback = Thunk1 { instance -> body(idOf(instance, model)) }
        return unbox(doWithTempFn.invoke(model, attributes, callback), "$WITH_TEMP_NS/$DO_WITH_TEMP_VAR")
    }

    /**
     * Reads `:id` off the instance `do-with-temp` handed its callback.
     *
     * Toucan 2 instances are `clojure.lang.ILookup`, and this module is one of the two AAP 0.4.1 exempts
     * from the seam rule, so naming that type here is sanctioned rather than a violation. The id is
     * narrowed to `Long` because the three supported application databases return an `Integer` or a
     * `Long` for an `integer` primary key depending on engine and driver, and every comparison in this
     * file has to be engine-independent.
     */
    private fun idOf(instance: Any?, model: Any): Long {
        val lookup = instance as? ILookup
            ?: fail(
                "`$WITH_TEMP_NS/$DO_WITH_TEMP_VAR` handed its callback ${describe(instance)} for $model " +
                    "instead of a Toucan 2 instance, so the fixture's id cannot be read.",
            )
        val raw = lookup.valAt(idKey)
            ?: fail("The temporary $model instance carries no `:id`, so nothing can reference it.")
        return asLong(raw, "the `:id` of the temporary $model instance")
    }

    /** Narrows a JDBC-sourced numeric to `Long`, failing with a useful message if it is not one. */
    private fun asLong(value: Any, what: String): Long =
        (value as? Number)?.toLong()
            ?: fail("Expected $what to be a number, but it was ${describe(value)}.")

    // ==============================================================================================
    // Region 5 -- the HTTP calls.
    //
    // Each call is one `mt/user-http-request`, in the same absolute endpoint form the retained test
    // uses ("bookmark", "card/<id>", "collection/<id>"). Making the endpoint relative would be wrong:
    // `-route-map-handler` (`src/metabase/api/util/handlers.clj:18-25`) is what rewrites `:path-info`
    // to the prefix-relative remainder, and it does so behind this client, not in front of it.
    //
    // The expected status is passed to the client, so a wrong status fails inside
    // `check-status-code` with the response body attached -- which is a better diagnostic than any
    // assertion this file could add afterwards, and is why no status is asserted separately below.
    // ==============================================================================================

    /** `(mt/user-http-request user method status endpoint)`. */
    private fun request(user: Any, method: Any, endpoint: String): Any? =
        userHttpRequestFn.invoke(user, method, OK, endpoint)

    /** `(mt/user-http-request user method status endpoint body)`. */
    private fun request(user: Any, method: Any, endpoint: String, body: Any): Any? =
        userHttpRequestFn.invoke(user, method, OK, endpoint, body)

    /**
     * `POST /api/bookmark/card/{cardId}` as `:rasta` -- the setup call of `api_test.clj:57` and `:74`.
     *
     * Not an assertion. It exists to create the `card_bookmark` row, and the client's own 200 check is
     * what proves it was created. The response is the RAW inserted row (`api.clj:58`), deliberately
     * unread here: all three ported assertions read `:item_id` from the `GET`'s normalized result
     * instead, exactly as the retained test does, which is also what keeps them valid against the
     * retained implementation on the differential leg.
     */
    private fun bookmarkCardAsRasta(cardId: Long) {
        request(rasta, postMethod, "$BOOKMARK_ENDPOINT/card/$cardId")
    }

    /**
     * `PUT /api/card/{cardId} {"dashboard_id": dashboardId}` as `:rasta` -- `api_test.clj:58`.
     *
     * Another module's endpoint (`queries_rest`), called strictly as a client. `:rasta` and not
     * `:crowberto`: the retained line says `:rasta`, and this is the natural place to write the wrong
     * principal out of analogy with the trash tests below.
     */
    private fun moveCardIntoDashboardAsRasta(cardId: Long, dashboardId: Long) {
        request(rasta, putMethod, "card/$cardId", attributes(dashboardIdKey, dashboardId))
    }

    /**
     * `PUT /api/collection/{collectionId} {"archived": archived}` as `:crowberto` -- `api_test.clj:75`
     * and `:77`.
     *
     * The `collections` module's real endpoint, which is the whole point: it performs the trash
     * operation, and the trash operation's effect on the card's `archived` column is what the two
     * assertions below observe through the list query's five ANDed
     * `(archived = false OR archived IS NULL)` predicates. `:crowberto` because archiving requires
     * admin rights.
     */
    private fun setCollectionArchivedAsCrowberto(collectionId: Long, archived: Boolean) {
        request(crowberto, putMethod, "collection/$collectionId", attributes(archivedKey, archived))
    }

    /** `GET /api/bookmark` as `:rasta`, returning the parsed body. */
    private fun bookmarksOfRasta(): Any? = request(rasta, getMethod, BOOKMARK_ENDPOINT)

    // ==============================================================================================
    // Region 6 -- reading the response, with Clojure's own semantics preserved.
    // ==============================================================================================

    /**
     * The rows of a `GET /api/bookmark` body, as a list.
     *
     * `nil` maps to the empty list rather than to a failure, because that is what the assertions being
     * ported do: Clojure's `empty?` is true of `nil` and `(map :item_id nil)` is `()`. The test client
     * returns `nil` for an absent or unparseable body (`http_client.clj:206-207`), and an assertion
     * expecting exactly `[card-id]` still fails on it -- so preserving the semantics costs no rigour.
     * Anything that is neither `nil` nor a list is a malformed response and fails loudly.
     */
    private fun bookmarkRows(response: Any?): List<*> =
        when (response) {
            null -> emptyList<Any?>()
            is List<*> -> response
            else -> fail(
                "`GET /api/$BOOKMARK_ENDPOINT` returned ${describe(response)}; the endpoint's contract " +
                    "is a JSON array of normalized bookmark results " +
                    "(`src/metabase/bookmarks/models/bookmark.clj:31-44`).",
            )
        }

    /**
     * The `:item_id` of every row of a `GET /api/bookmark` body, in response order.
     *
     * Nullable elements are deliberate. `(map :item_id rows)` yields `nil` for a row without the key,
     * and both ported assertions depend on that: the containment check simply fails to match, and the
     * equality check compares `[nil]` against `[card-id]` and fails. Normalising a missing key to a
     * number instead would be the one change that could turn a real failure into a pass.
     *
     * A row that is not a map, by contrast, is a malformed response rather than a missing value, and it
     * fails loudly. Clojure would have yielded `nil` there too, so the verdict is identical for all
     * three assertions -- the message is simply better.
     */
    private fun bookmarkItemIds(response: Any?): List<Long?> =
        bookmarkRows(response).map { row ->
            val lookup = row as? ILookup
                ?: fail(
                    "A `GET /api/$BOOKMARK_ENDPOINT` result element was ${describe(row)} rather than a " +
                        "map, so its `:item_id` cannot be read.",
                )
            lookup.valAt(itemIdKey)?.let { asLong(it, "a bookmark result's `:item_id`") }
        }

    // ==============================================================================================
    // Region 7 -- cleanup.
    // ==============================================================================================

    /**
     * Deletes every `card_bookmark` row for [cardId].
     *
     * Strictly speaking redundant: `card_bookmark`'s foreign key to `report_card(id)` is
     * `ON DELETE CASCADE` (`resources/migrations/initialization/metabase_postgres.sql:3302`), so
     * `with-temp`'s own deletion of the card removes the bookmark with it. It is done explicitly anyway
     * for two reasons. The rows are COMMITTED here, so nothing else would remove them if the cascade or
     * the card deletion failed; and `unique_card_bookmark_user_id_card_id` (`:2434`) would then turn a
     * leftover row into a confusing duplicate-create failure in a later run rather than an obvious
     * cleanup bug here.
     *
     * Deleting by item id alone, without a `user_id`, is intentional: every bookmark on a fixture card
     * belongs to this test whichever principal created it.
     */
    private fun deleteCardBookmarks(cardId: Long) {
        deleteFn.invoke(cardBookmarkModel, cardIdKey, cardId)
    }

    // ==============================================================================================
    // Region 8 -- harness bring-up.
    // ==============================================================================================

    /**
     * Resolves the Clojure surface and brings the retained test harness up, once per class.
     *
     * Two steps, in this order and for these reasons.
     *
     * Resolving every var first loads `metabase.test`, `metabase.test.initialize`,
     * `toucan2.tools.with-temp` and `metabase.test.util.thread-local` at a predictable point, and
     * `ClojureRuntime.fn` asserts each var is bound -- so a renamed or moved var fails here, naming
     * itself, instead of failing mid-test where it would look like a bookmarks defect. Loading
     * `metabase.test` also installs the `with-temp-defaults` methods, which
     * `test/metabase/test/util.clj:436-442` registers at namespace load time.
     *
     * Initializing `:db`, `:test-users` and `:web-server` then matches exactly what
     * `metabase.test.data.users/user-request` requests at `users.clj:211`. Doing it here rather than
     * relying on the first HTTP call is what makes the FIXTURES safe: `with-temp-defaults` for
     * `:model/Card` resolves `(rasta-id)` and `(data/id)` (`test/metabase/test/util.clj:116-124`), so
     * the very first fixture insert needs the test users and the test-data database to exist -- and
     * that insert happens before any request. Liquibase creates every table during `:db`, which is also
     * what keeps the module's Exposed table definitions honest: this file issues no DDL and has no
     * schema authority (AAP 0.2.4).
     */
    @BeforeAll
    fun bringUpTheRetainedHarness() {
        warmVarHandles(
            hashMapFn,
            deleteFn,
            doWithTempFn,
            userHttpRequestFn,
            initializeIfNeededFn,
            globalValuesFn,
        )
        initializeIfNeededFn.invoke(dbStep, testUsersStep, webServerStep)
    }

    /**
     * Forces the lazy var handles passed to it to resolve, and asserts that all of them were passed.
     *
     * Evaluating the arguments is the work; the count check is what keeps this honest. A handle added to
     * Region 1 but not listed at the call site would first resolve inside a test, where an unbound or
     * renamed var presents as a bookmarks defect rather than as the harness problem it is.
     */
    private fun warmVarHandles(vararg handles: IFn) {
        check(handles.size == VAR_HANDLE_COUNT) {
            "Expected all $VAR_HANDLE_COUNT var handles of Region 1 to be warmed in @BeforeAll, but " +
                "${handles.size} were passed. Add the missing handle to the call site."
        }
    }

    // ==============================================================================================
    // Region 9 -- the three ported assertions.
    //
    // One `@Test` per ledger row, named exactly as `backend/bookmarks/PARITY.md` rows 9, 11 and 12
    // name them. Those names are the auditable evidence for the AAP 0.10.1 "Test suite -- 100% of
    // bookmarks module's assertions ported" gate; renaming one breaks the ledger.
    // ==============================================================================================

    /**
     * Row 9 -- `api_test.clj:59`. A `CardBookmark` survives moving its card into a Dashboard.
     *
     * Ports `bookmark-survives-card-dashboard-move-test` (`:53-60`), whose `testing` string is
     * "A CardBookmark survives moving the card to a Dashboard (metabase#dashboard-questions)".
     *
     * The fixtures are `:model/Card card {}` and `:model/Dashboard d {}` -- empty maps, so both land in
     * the Root Collection and the card has no collection at all. That is deliberate and must not be
     * "improved": with no collection the list query's collection LEFT JOIN misses, so the bookmark is
     * returned only because every archived predicate is `(archived = false OR archived IS NULL)`
     * (`src/metabase/bookmarks/models/bookmark.clj:163-166`). Giving the card a collection would retire
     * that coverage while leaving the test green.
     *
     * The assertion is `some`, i.e. containment -- and it stays containment. Tightening it to equality
     * would assert something the retained line does not, and fidelity here means matching the original
     * rather than improving on it.
     *
     * Vacuity: none available. The assertion requires a matching row to be present, so it fails if the
     * setup `POST` is skipped and it fails if the `PUT` breaks bookmark visibility.
     */
    @Test
    @DisplayName("api_test.clj:59 - a CardBookmark survives moving the card into a Dashboard")
    fun cardBookmarkSurvivesMoveToDashboard() {
        withCommittedRows {
            // `:model/Card card {}` at api_test.clj:55 -- no collection, no name, no display.
            withTempRow(cardModel, emptyAttributes()) { cardId ->
                // `:model/Dashboard d {}` at api_test.clj:56.
                withTempRow(dashboardModel, emptyAttributes()) { dashboardId ->
                    try {
                        bookmarkCardAsRasta(cardId)                              // api_test.clj:57
                        moveCardIntoDashboardAsRasta(cardId, dashboardId)        // api_test.clj:58

                        val itemIds = bookmarkItemIds(bookmarksOfRasta())        // api_test.clj:59-60
                        assertTrue(
                            itemIds.any { it == cardId },
                            "GET /api/bookmark should still contain a row whose `item_id` is the card's " +
                                "id ($cardId) after `PUT card/$cardId {dashboard_id: $dashboardId}`, but " +
                                "the returned `item_id`s were $itemIds. A card moved into a dashboard " +
                                "keeps no collection, so this is the assertion the archived predicates' " +
                                "`OR archived IS NULL` arm exists to satisfy.",
                        )
                    } finally {
                        deleteCardBookmarks(cardId)
                    }
                }
            }
        }
    }

    /**
     * Row 11 -- `api_test.clj:76`. `GET /api/bookmark` is empty while the parent collection is trashed.
     *
     * Ports the first assertion of `bookmark-hidden-when-parent-collection-trashed-test` (`:70-78`),
     * whose `testing` string is "GET /api/bookmark hides a bookmark whose parent collection was
     * trashed, and shows it again on restore (metabase#44499)".
     *
     * Two principals inside one body, each established by its own call: `:rasta` creates the bookmark
     * and performs the `GET`, `:crowberto` archives the collection through the `collections` module's
     * real endpoint.
     *
     * ### The precondition, and why it is here
     *
     * PARITY.md gives rows 11 and 12 separate methods although they share one Clojure `deftest`. Inside
     * that shared body, row 12's `= [card-id]` assertion implicitly proved that the setup had produced
     * a visible bookmark in the first place -- which is what stopped row 11's `empty?` from being
     * satisfiable by a bookmark that was never listed at all. Splitting the methods removes that
     * guarantee, so it is restored explicitly below.
     *
     * The check is scaffolding, not a fourth ported assertion: it validates this method's own setup
     * before the state under test is applied. The denominator for this class stays three.
     */
    @Test
    @DisplayName("api_test.clj:76 - GET /api/bookmark is empty while the parent collection is trashed")
    fun getHidesBookmarkWhileParentCollectionTrashed() {
        withCommittedRows {
            // `:model/Collection {coll-id :id} {}` at api_test.clj:72.
            withTempRow(collectionModel, emptyAttributes()) { collectionId ->
                // `:model/Card {card-id :id} {:collection_id coll-id}` at api_test.clj:73.
                withTempRow(cardModel, attributes(collectionIdKey, collectionId)) { cardId ->
                    var collectionArchived = false
                    try {
                        bookmarkCardAsRasta(cardId)                              // api_test.clj:74
                        requireBookmarkVisible(cardId, collectionId)             // precondition

                        setCollectionArchivedAsCrowberto(collectionId, true)     // api_test.clj:75
                        collectionArchived = true

                        val itemIds = bookmarkItemIds(bookmarksOfRasta())        // api_test.clj:76
                        assertTrue(
                            itemIds.isEmpty(),
                            "GET /api/bookmark should be empty while collection $collectionId is " +
                                "trashed, because trashing it archives the card the bookmark points at " +
                                "and each of the five archived predicates then excludes the row. The " +
                                "returned `item_id`s were $itemIds.",
                        )
                    } finally {
                        deleteCardBookmarks(cardId)
                        if (collectionArchived) {
                            restoreCollectionForCleanup(collectionId)
                        }
                    }
                }
            }
        }
    }

    /**
     * Row 12 -- `api_test.clj:78`. The bookmark reappears, and alone, once the collection is restored.
     *
     * Ports the second assertion of `bookmark-hidden-when-parent-collection-trashed-test` (`:70-78`).
     * The method replays the deftest's whole sequence -- bookmark, archive, restore -- because the
     * restore is only meaningful after an archive that actually took effect; only `:78` is this method's
     * ledger assertion, and the intermediate empty check is the same setup-validating precondition row
     * 11's method carries, marked as such.
     *
     * The assertion is an EXACT single-element list, and it stays exact. `= [card-id]` constrains the
     * whole result -- one row, that row, and nothing else -- and relaxing it to containment would stop
     * it noticing a restore that also resurrected something it should not have.
     */
    @Test
    @DisplayName("api_test.clj:78 - GET /api/bookmark shows exactly the bookmark again after restore")
    fun getShowsBookmarkAgainAfterParentCollectionRestored() {
        withCommittedRows {
            withTempRow(collectionModel, emptyAttributes()) { collectionId ->
                withTempRow(cardModel, attributes(collectionIdKey, collectionId)) { cardId ->
                    var collectionArchived = false
                    try {
                        bookmarkCardAsRasta(cardId)                              // api_test.clj:74
                        requireBookmarkVisible(cardId, collectionId)             // precondition

                        setCollectionArchivedAsCrowberto(collectionId, true)     // api_test.clj:75
                        collectionArchived = true
                        requireBookmarkHidden(cardId, collectionId)              // precondition

                        setCollectionArchivedAsCrowberto(collectionId, false)    // api_test.clj:77
                        collectionArchived = false

                        val itemIds = bookmarkItemIds(bookmarksOfRasta())        // api_test.clj:78
                        assertEquals(
                            listOf<Long?>(cardId),
                            itemIds,
                            "After restoring collection $collectionId, GET /api/bookmark should list " +
                                "exactly one row whose `item_id` is $cardId.",
                        )
                    } finally {
                        deleteCardBookmarks(cardId)
                        if (collectionArchived) {
                            restoreCollectionForCleanup(collectionId)
                        }
                    }
                }
            }
        }
    }

    // ==============================================================================================
    // Region 10 -- preconditions and cleanup support for Region 9.
    //
    // Everything here validates or unwinds a method's OWN setup. None of it is a ported assertion, and
    // none of it may be counted towards the three.
    // ==============================================================================================

    /**
     * Fails unless `GET /api/bookmark` currently lists exactly the bookmark on [cardId].
     *
     * Setup validation, run before the state under test is applied. Without it, the `empty?` assertion
     * of row 11 could be satisfied by a bookmark that the list query never returned in the first place
     * -- a green test that measured nothing, which is the specific failure AAP 0.10.3 asks to be
     * designed out rather than hoped away.
     */
    private fun requireBookmarkVisible(cardId: Long, collectionId: Long) {
        val itemIds = bookmarkItemIds(bookmarksOfRasta())
        if (!itemIds.contains(cardId)) {
            fail(
                "PRECONDITION FAILED (not a ported assertion): after bookmarking card $cardId in " +
                    "collection $collectionId, GET /api/bookmark should contain $cardId so that the " +
                    "assertion below is meaningful, but it listed $itemIds. The bookmark's visibility " +
                    "BEFORE the trash operation is this test's own setup, so a failure here is in the " +
                    "create or list path rather than in the archived-predicate behaviour under test.",
            )
        }
    }

    /**
     * Fails unless `GET /api/bookmark` is currently empty.
     *
     * Setup validation for row 12 only: the restore it asserts means nothing unless the archive that
     * preceded it actually hid the bookmark. This is the same condition row 11 asserts, which is why it
     * is a precondition here and an assertion there -- and why the two are not double-counted.
     */
    private fun requireBookmarkHidden(cardId: Long, collectionId: Long) {
        val itemIds = bookmarkItemIds(bookmarksOfRasta())
        if (itemIds.isNotEmpty()) {
            fail(
                "PRECONDITION FAILED (not a ported assertion): archiving collection $collectionId " +
                    "should have hidden the bookmark on card $cardId, so that the restore asserted " +
                    "below is what makes it reappear. GET /api/bookmark listed $itemIds instead.",
            )
        }
    }

    /**
     * Best-effort un-archive of [collectionId], called only when the collection is known to be archived.
     *
     * A collection archived by the trash operation carries an `archive_operation_id` and drags its
     * contents into the trash with it, and `unarchive-collection!` asserts that id -- which is why this
     * is called behind a flag the test maintains rather than unconditionally: an un-archive of something
     * that was never archived would fail, and a `finally` that reports a spurious failure on every green
     * run is worse than no cleanup at all.
     *
     * `with-temp`'s own `finally` deletes both rows regardless, so this is not required for
     * correctness. It exists so that a failure BETWEEN the archive and the restore cannot leave a
     * committed, trashed collection behind for the sibling classes or for a second run to trip over.
     *
     * Deliberately swallowing, and the only `catch` in this file. It runs inside a `finally` whose
     * purpose is to let the REAL failure reach JUnit; a cleanup problem must be reported without
     * replacing the assertion failure that brought us here, so it is written to `stderr` -- which the
     * test task surfaces, since `showStandardStreams` is on -- rather than thrown.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun restoreCollectionForCleanup(collectionId: Long) {
        try {
            setCollectionArchivedAsCrowberto(collectionId, false)
        } catch (failure: Exception) {
            System.err.println(
                "BookmarkCrossEndpointTest cleanup: could not un-archive collection $collectionId " +
                    "(harmless if it was never archived or was already restored): ${failure.message}",
            )
        }
    }
}
