/*
 * backend/module-verification/src/test/kotlin/metabase/verification/BookmarkDifferentialResponseTest.kt
 *
 * The differential FULL-RESPONSE harness of AAP 0.10.2.
 *
 * WHAT THIS CLASS MEASURES
 * ==================================================================================
 * Every `/api/bookmark` scenario, driven twice through two IDENTICALLY COMPOSED Ring
 * stacks whose only difference is the mounted handler:
 *
 *   retained leg   (metabase.api.macros/ns-handler 'metabase.bookmarks.api)
 *   ported leg     metabase.compat.RingEntryPoint.ringHandler("/bookmark")
 *
 * and compares the WHOLE response -- status, the complete top-level key set, the JSON
 * type of every value, the exact values of the fixed fields, row order, the error
 * envelope, and the allow-listed response headers.
 *
 * WHY IT HAS TO EXIST, AND WHAT IT REPLACES
 * ==================================================================================
 * Three oracles already exist and none of them is this one. `BookmarksUnionQueryTest`
 * compares the list query's RESULTS against `bookmarks-for-user`.
 * `BoundaryFacadeParityTest` compares the facade's decisions against native
 * permission calls. The CI differential leg (`.github/workflows/backend.yml`, job
 * `be-bookmarks-differential`) runs the retained Clojure suite twice across the
 * rollback switch -- which proves the retained ASSERTIONS still pass, and asserts
 * nothing about the 8 failure contracts of `backend/bookmarks/PARITY.md` 9, because
 * all 42 of that suite's round trips assert a success status (PARITY 2.2).
 *
 * The consequence was measurable rather than theoretical: the entire Kotlin suite
 * hand-composed request bodies as a `ByteArrayInputStream`, a shape the host's
 * `wrap-json-body` never produces, so nothing exercised the host's real request
 * middleware and `PUT /api/bookmark/ordering` shipped answering 500 to every real
 * JSON client. That defect is fixed; this class is what makes its class of defect
 * visible. Its central scenario is therefore [putOrderingRewritesTheWholeOrdering],
 * where the body arrives DECODED because `wrap-json-body` is in the chain.
 *
 * HOW THE TWO STACKS ARE COMPOSED -- production's own constructors, not a subset
 * ==================================================================================
 * A bare handler comparison would not be comparable: neither leg would carry
 * authentication, JSON handling or the host's error mapping. Rather than hand-pick a
 * middleware subset -- which would be a judgement about what matters, made by the
 * thing under test -- each leg is built with the SAME TWO PUBLIC CONSTRUCTORS the
 * repository's own test handler uses (`test/metabase/server/test_handler.clj:9-13`):
 *
 *     (server/make-handler (server/make-routes api-routes))
 *
 * over a one-entry api-routes handler shaped exactly like the real one:
 *
 *     (handlers/routes
 *       (handlers/route-map-handler {"/bookmark" (probe (routes.common/+auth leaf))})
 *       #'metabase.api-routes.routes/not-found-handler)
 *
 * `make-handler` applies the WHOLE production middleware onion
 * (`src/metabase/server/handler.clj:83-105`), so both legs carry, among the rest, the
 * five wrappers this comparison cannot do without:
 *
 *  - `mw.session/wrap-session-key` (`:104`) and `wrap-current-user-info` (`:101`) and
 *    `bind-current-user` (`:100`) -- identity, established from a real `:model/Session`
 *    row on the calling thread, never reconstructed (AAP 0.7.3).
 *  - `mw.json/wrap-json-body` (`:90`) -- installs a DECODED
 *    `clojure.lang.PersistentArrayMap` as `:body`, which is the production fact the
 *    rest of the suite cannot reach.
 *  - `mw.json/wrap-streamed-json-response` (`:92`) -- serializes a collection body,
 *    which is what makes the retained side's bytes comparable with the ported side's.
 *  - `mw.exceptions/catch-api-exceptions` (`:85`) and `catch-uncaught-exceptions`
 *    (`:84`) -- both legs deliver failures through `raise`, and without these a thrown
 *    outcome would escape as a Kotlin exception on one side and a Clojure one on the
 *    other instead of as the response a client sees.
 *  - `mw.security/add-security-headers` (`:89`), `mw.misc/add-content-type` (`:108`)
 *    and `mw.misc/add-version` (`:107`) -- the three sources of the headers AAP
 *    0.10.2's allow-list names. Without them the header comparison would have nothing
 *    to compare.
 *
 * `routes.common/+auth` (`src/metabase/api/routes/common.clj:109-111`) wraps each leaf
 * exactly as `src/metabase/api_routes/routes.clj:186-188` wraps it, so the
 * unauthenticated contract is a pass-through on both sides rather than a
 * reimplementation.
 *
 * WHY `:path-info` IS NOT SET BY HAND
 * ==================================================================================
 * Because the route map is not bypassed. Requests carry an absolute `:uri` -- the same
 * `{:accept, :headers, :query-string, :remote-addr, :request-method, :uri, :body}`
 * shape `build-mock-request` produces for every retained bookmarks test
 * (`test/metabase/test/http_client.clj:366-395`) -- and the prefix-relative rewrite is
 * performed by the production code that performs it in production:
 * compojure's `(context "/api" ...)` (`src/metabase/server/routes.clj:123`) strips
 * `/api`, then `-route-map-handler` splits the first segment and rewrites `:path-info`
 * to the remainder (`src/metabase/api/util/handlers.clj:18-25`). Pre-computing
 * `"/"`, `"/card/42"` and `"/ordering"` would have emulated that step; letting the
 * host perform it EXERCISES it, on both legs, and is the reason a wrong relative-path
 * assumption cannot hide here.
 *
 * TWO OBSERVATION POINTS, AND WHY THE INNER ONE IS NEEDED
 * ==================================================================================
 * A transparent probe sits where `-route-map-handler` sits -- immediately outside
 * `+auth` -- recording what the mounted handler answered before the onion touches it.
 * It is needed for the fall-through cases. `add-security-headers*` does
 * `(update response :headers ...)` (`src/metabase/server/middleware/security.clj:588`),
 * and `(update nil :headers f)` is `{:headers {...}}`, so a declined request is no
 * longer recognisable as `nil` at the outer boundary. The probe makes "the module
 * declined, and the HOST answered" an assertion rather than an inference: a ported leg
 * that invented its own 404 would show `declined = false` against the retained leg's
 * `true` even though both outer statuses are 404.
 *
 * ONE FIXTURE PER LEG, PER SCENARIO
 * ==================================================================================
 * A mutating scenario cannot share database state -- the first leg's `POST` would make
 * the second a duplicate -- so every scenario is a thunk executed twice, each execution
 * inside its own freshly built fixture (PARITY 9.2). Generated keys therefore differ
 * between legs BY CONSTRUCTION, which is what forces the three comparison treatments
 * below. Fixtures are rollback-only transactions rather than committed rows: a
 * top-level `with-temp` opens one (`test/metabase/test/redefs.clj:26-29`), and
 * `AppDbDataSource` joins toucan2.connection's `*current-connectable*` when one is in
 * effect, so the ported module reads the same uncommitted rows the retained
 * implementation reads. No committed row is created anywhere in this file.
 *
 * THE THREE TREATMENTS (AAP 0.10.2, PARITY 9.2) -- NOT COLLAPSED
 * ==================================================================================
 *  - EXACT, by equality on parsed structures: status; the complete top-level key set
 *    with nothing added, dropped or renamed; the JSON type of every value; `type`,
 *    `model`, `name`, `description`, `display`, `card_type`, `authority_level`,
 *    `is_remote_synced`, `archived`; row order; and for an error the `message`, the
 *    `errors` map and the `specific-errors` map.
 *  - RELATIONAL: `item_id`, `user_id` and the `GET` row's compound `id` are asserted
 *    against THAT LEG'S OWN fixture, and the compound `id` against `"<type>-" +
 *    item_id` of the SAME response. Cross-leg equality is never asserted for them and
 *    none is discarded -- each is replaced, after its own assertion, by a token derived
 *    from the fixture entity it identifies.
 *  - CANONICALIZED: the `POST` row's surrogate `id` is asserted to be a positive
 *    integer and replaced by a position-derived token; `created_at` is first compared
 *    LEXICALLY across the legs (JSON type, separator, fractional-second precision, zone
 *    representation) and only then normalized, because the two legs genuinely execute at
 *    two different moments; response headers are compared over the named allow-list --
 *    `Content-Type` plus any `Cache-Control` or `X-`prefixed header -- with `Date`,
 *    `Content-Length`, `Server`, `Last-Modified`, `Content-Security-Policy` and session
 *    cookies excluded, the last two because they carry a per-request nonce and a random
 *    browser id.
 *
 * Bodies are compared as PARSED STRUCTURES, so JSON member order is not asserted while
 * the key set is.
 *
 * WHY IT CANNOT PASS VACUOUSLY
 * ==================================================================================
 * Two legs that broke identically would agree. Every scenario therefore also asserts
 * the status the RETAINED contract requires, on both legs, independently of the
 * comparison; every fixture-bearing scenario asserts its relational fields against its
 * own fixture ids; the callback wrappers box their result so a fixture that never ran
 * its body is a failure rather than a silent pass; and the accepted-deviation cases
 * assert the two DIFFERENT documented bodies, so a leg that changed either way fails.
 *
 * WHAT IT DOES NOT COVER
 * ==================================================================================
 *  - The collection content-validation 400. Its enterprise implementation is gated on
 *    the `:library` premium feature, so with no token the OSS no-op returns `true` and
 *    the refusal is unreachable through the endpoint. Its 12 differential cases live in
 *    `BoundaryFacadeParityTest` instead (AAP 0.9.1.1).
 *  - A malformed JSON body. `wrap-json-body` answers it before dispatch
 *    (`src/metabase/server/middleware/json.clj:101-112`), so neither leg sees it;
 *    PARITY 10.6 records it as host behaviour.
 *  - SQL text, connection topology and packaging. Those are
 *    `BookmarksUnionQueryTest` and `ModulePackagingTest`.
 *
 * ENGINE NEUTRALITY
 * ==================================================================================
 * Nothing here assumes H2. `:module-verification:test` runs on H2, PostgreSQL and
 * MySQL (`.github/workflows/backend.yml`, `be-gradle-check`), and every assertion is
 * either leg-against-leg or an engine-neutral invariant. The one place engines
 * genuinely differ -- the NULL position of `bookmark_ordering.ordering`, `ASC NULLS
 * LAST` on PostgreSQL and H2 against plain `ASC` on MySQL
 * (`src/metabase/bookmarks/models/bookmark.clj:172-177`) -- is handled by asserting the
 * relative order WITHIN the ordered rows and WITHIN the unordered rows, never a fixed
 * interleaving.
 *
 * CONCURRENCY
 * ==================================================================================
 * Single-threaded by construction and by requirement, exactly as its two siblings:
 * `maxParallelForks = 1`, no JUnit parallel opt-in, one application database, and every
 * dispatch synchronous on the calling thread so the identity bindings of AAP 0.7.3
 * hold. No executor exists anywhere in this file.
 */

package metabase.verification

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.ILookup
import metabase.compat.ClojureRuntime
import metabase.compat.RingEntryPoint
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("/api/bookmark differential full-response parity (AAP 0.10.2)")
class BookmarkDifferentialResponseTest {

    // ==============================================================================================
    // Region 1 -- the Clojure surface, named once.
    //
    // Every namespace and var this file reaches is listed here so the whole retained-Clojure surface
    // can be audited from one block. AAP 0.5.2's TEST-ONLY allow-list names
    // `backend/module-verification` as a permitted Clojure caller; nothing here ships on any
    // production classpath.
    // ==============================================================================================

    private companion object {
        const val CLOJURE_CORE_NS = "clojure.core"
        const val JSON_NS = "metabase.util.json"

        /** `ns-handler` -- the retained leaf, and what `routes.clj:158-160` builds from the symbol. */
        const val API_MACROS_NS = "metabase.api.macros"

        /** `+auth` -- the authentication wrapper the route map applies to `/bookmark`. */
        const val ROUTES_COMMON_NS = "metabase.api.routes.common"

        /** `routes` and `route-map-handler` -- the api-routes shape, reused rather than imitated. */
        const val HANDLERS_NS = "metabase.api.util.handlers"

        /** `not-found-handler` -- the host's own terminal 404, read rather than reproduced. */
        const val API_ROUTES_NS = "metabase.api-routes.routes"

        /** `make-routes` and `make-handler` -- the two constructors the test handler uses. */
        const val SERVER_CORE_NS = "metabase.server.core"

        /** The retained bookmarks namespace, required so `the-ns` can resolve it. */
        const val RETAINED_BOOKMARKS_NS = "metabase.bookmarks.api"

        const val TEST_NS = "metabase.test"
        const val TEST_UTIL_NS = "metabase.test.util"
        const val TEST_INITIALIZE_NS = "metabase.test.initialize"
        const val TEST_USERS_NS = "metabase.test.data.users"
        const val BRIDGE_NS = "metabase.compat.test-bridge"
        const val TOUCAN_NS = "toucan2.core"

        const val HASH_MAP_VAR = "hash-map"
        const val APPLY_VAR = "apply"
        const val GET_VAR = "get"
        const val ASSOC_VAR = "assoc"
        const val HASH_SET_VAR = "hash-set"
        const val JSON_DECODE_VAR = "decode"
        const val NS_HANDLER_VAR = "ns-handler"
        const val PLUS_AUTH_VAR = "+auth"
        const val ROUTES_VAR = "routes"
        const val ROUTE_MAP_HANDLER_VAR = "route-map-handler"
        const val NOT_FOUND_HANDLER_VAR = "not-found-handler"
        const val MAKE_ROUTES_VAR = "make-routes"
        const val MAKE_HANDLER_VAR = "make-handler"
        const val INITIALIZE_IF_NEEDED_VAR = "initialize-if-needed!"
        const val USERNAME_TO_TOKEN_VAR = "username->token"
        const val USER_TO_ID_VAR = "user->id"
        const val TEST_DATA_ID_VAR = "id"
        const val LIST_FIXTURE_VAR = "do-with-bookmark-list-fixture"
        const val TARGET_FIXTURE_VAR = "do-with-target-fixture"
        const val SESSION_PRINCIPAL_VAR = "do-with-session-principal"
        const val COUNT_VAR = "count"

        /**
         * The six models a bookmark fixture writes, as `:model/...` names.
         *
         * Read back after every fixture by [assertingNothingCommitted]. Bookmark rows are the only
         * rows this file needs to police: item rows come from `with-temp` and are its business,
         * whereas a bookmark row that outlived its fixture would be read by every later
         * `GET /api/bookmark` in the JVM, because that query is scoped by user and nothing else
         * (`src/metabase/bookmarks/api.clj:37-42`).
         */
        val OWNED_MODELS = listOf(
            "CardBookmark",
            "DashboardBookmark",
            "CollectionBookmark",
            "DocumentBookmark",
            "ExplorationBookmark",
            "BookmarkOrdering",
        )

        /** The one prefix this file mounts, and the one `RingEntryPoint` is asked for. */
        const val PREFIX = "/bookmark"

        /** Absolute request URIs. `*url-prefix*` is `"/api"` (`http_client.clj:42-45`). */
        const val URI_ROOT = "/api/bookmark"
        const val URI_ORDERING = "/api/bookmark/ordering"

        /** The session header `build-request-map` uses (`session.clj:53`). */
        const val SESSION_HEADER = "x-metabase-session"
        const val CONTENT_TYPE_HEADER = "content-type"
        const val JSON_CONTENT_TYPE = "application/json"

        /** The five targets, in the order `src/metabase/bookmarks/api.clj:14-17` declares them. */
        val TARGETS = listOf("card", "dashboard", "collection", "document", "exploration")

        /** Each target's item-id column, from the `lookup` map at `api.clj:25-31`. */
        val ITEM_ID_COLUMNS = mapOf(
            "card" to "card_id",
            "dashboard" to "dashboard_id",
            "collection" to "collection_id",
            "document" to "document_id",
            "exploration" to "exploration_id",
        )

        /** Longest value rendered into a failure message, so a huge body cannot bury the reason. */
        const val MAX_RENDERED_LENGTH = 400

        /** Statuses named rather than spelled, because every scenario states one. */
        const val OK = 200L
        const val NO_CONTENT = 204L
        const val BAD_REQUEST = 400L
        const val UNAUTHORIZED = 401L
        const val FORBIDDEN = 403L
        const val NOT_FOUND = 404L

        /** The retained bodies of the two generic refusals (`src/metabase/api/common.clj:264,282`). */
        const val NOT_FOUND_BODY = "Not found."
        const val FORBIDDEN_BODY = "You don't have permissions to do that."

        /** `+auth`'s answer for a caller with no session (`src/metabase/api/response.clj`). */
        const val UNAUTHENTICATED_BODY = "Unauthenticated"

        /** The host's terminal 404 body (`src/metabase/api_routes/routes.clj:151-156`). */
        const val ENDPOINT_MISSING_BODY = "API endpoint does not exist."

        /**
         * `ensure-scopes-checked`'s own refusal (`src/metabase/api/macros/scope.clj:79-82`).
         *
         * Named so a scope refusal cannot be confused with a permission 403, whose body is
         * [FORBIDDEN_BODY]: the two statuses are the same and only the entity tells them apart.
         */
        const val SCOPE_REFUSED_ERROR = "scope_not_permitted"

        /**
         * The `:token-scopes` key an OAuth bearer token installs (`session.clj:294-306`), and the
         * scope this file grants when it wants a RESTRICTED token.
         *
         * Any scope no bookmarks endpoint declares would do -- none of the four declares one at all
         * (`src/metabase/bookmarks/api.clj:37-87`) -- so this is a real registered scope chosen for
         * being unmistakably unrelated to bookmarks rather than for what it grants.
         */
        const val TOKEN_SCOPES_KEY_NAME = "token-scopes"
        const val RESTRICTED_SCOPE = "agent:query"

        /**
         * The sentinel that marks a token unrestricted (`src/metabase/api/macros/scope.clj:74-78`),
         * as its fully-qualified keyword: session auth and an unscoped JWT both carry it, which is why
         * the deviation `PARITY.md` §10.9 records was invisible to every ordinary caller for as long
         * as it stood. It is closed now — the guard reads the route-parameter patterns the module
         * publishes — and the restricted-token rows below hold both legs to the same answer.
         */
        const val SCOPE_NS = "metabase.api.macros.scope"
        const val UNRESTRICTED_SCOPE_NAME = "unrestricted"
    }

    // ----------------------------------------------------------------------------------------------
    // Var handles. Lazy because a field initializer runs when JUnit constructs the class, before
    // `@BeforeAll` has brought the application database up, and `ClojureRuntime.fn` asserts the var is
    // bound. Resolution is memoized inside `ClojureRuntime`.
    // ----------------------------------------------------------------------------------------------

    private val hashMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, HASH_MAP_VAR) }
    private val assocFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, ASSOC_VAR) }
    private val hashSetFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, HASH_SET_VAR) }
    private val applyFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, APPLY_VAR) }
    private val getFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, GET_VAR) }
    private val jsonDecodeFn: IFn by lazy { ClojureRuntime.fn(JSON_NS, JSON_DECODE_VAR) }
    private val nsHandlerFn: IFn by lazy { ClojureRuntime.fn(API_MACROS_NS, NS_HANDLER_VAR) }
    private val plusAuthFn: IFn by lazy { ClojureRuntime.fn(ROUTES_COMMON_NS, PLUS_AUTH_VAR) }
    private val routesFn: IFn by lazy { ClojureRuntime.fn(HANDLERS_NS, ROUTES_VAR) }
    private val routeMapHandlerFn: IFn by lazy { ClojureRuntime.fn(HANDLERS_NS, ROUTE_MAP_HANDLER_VAR) }
    private val makeRoutesFn: IFn by lazy { ClojureRuntime.fn(SERVER_CORE_NS, MAKE_ROUTES_VAR) }
    private val makeHandlerFn: IFn by lazy { ClojureRuntime.fn(SERVER_CORE_NS, MAKE_HANDLER_VAR) }
    private val initializeIfNeededFn: IFn by lazy {
        ClojureRuntime.fn(TEST_INITIALIZE_NS, INITIALIZE_IF_NEEDED_VAR)
    }
    private val usernameToTokenFn: IFn by lazy { ClojureRuntime.fn(TEST_USERS_NS, USERNAME_TO_TOKEN_VAR) }
    private val userToIdFn: IFn by lazy { ClojureRuntime.fn(TEST_USERS_NS, USER_TO_ID_VAR) }
    private val testDataIdFn: IFn by lazy { ClojureRuntime.fn(TEST_NS, TEST_DATA_ID_VAR) }
    private val listFixtureFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, LIST_FIXTURE_VAR) }
    private val targetFixtureFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, TARGET_FIXTURE_VAR) }
    private val sessionPrincipalFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, SESSION_PRINCIPAL_VAR) }
    private val countFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, COUNT_VAR) }

    /**
     * The host's terminal 404 handler, read out of the route namespace rather than rebuilt.
     *
     * It is a `def`, so it is DEREFERENCED, not invoked as a var of arity 0. Reading the host's own
     * value is what makes the fall-through comparison assert the retained, localized body
     * (`API endpoint does not exist.`) rather than a copy of it that could drift.
     */
    private val notFoundHandler: Any by lazy {
        ClojureRuntime.deref(API_ROUTES_NS, NOT_FOUND_HANDLER_VAR)
            ?: fail("`$API_ROUTES_NS/$NOT_FOUND_HANDLER_VAR` is nil; the host's terminal 404 is gone.")
    }

    // Keywords: request-map keys, harness steps and principals.
    private val acceptKey: Any by lazy { ClojureRuntime.keyword(null, "accept") }
    private val headersKey: Any by lazy { ClojureRuntime.keyword(null, "headers") }
    private val queryStringKey: Any by lazy { ClojureRuntime.keyword(null, "query-string") }
    private val remoteAddrKey: Any by lazy { ClojureRuntime.keyword(null, "remote-addr") }
    private val requestMethodKey: Any by lazy { ClojureRuntime.keyword(null, "request-method") }
    private val uriKey: Any by lazy { ClojureRuntime.keyword(null, "uri") }
    private val bodyKey: Any by lazy { ClojureRuntime.keyword(null, "body") }
    private val statusKey: Any by lazy { ClojureRuntime.keyword(null, "status") }
    private val userIdKey: Any by lazy { ClojureRuntime.keyword(null, "user_id") }
    private val tokenScopesKey: Any by lazy { ClojureRuntime.keyword(null, TOKEN_SCOPES_KEY_NAME) }

    /**
     * The two `:token-scopes` values [aRestrictedTokenIsTreatedIdenticallyOnBothLegs]
     * uses: a set carrying one unrelated scope, and a set carrying only the `::unrestricted` sentinel.
     *
     * Both are real `clojure.lang.IPersistentSet` values, built by `clojure.core/hash-set`, because
     * `ensure-scopes-checked` calls `contains?` on whatever it finds
     * (`src/metabase/api/macros/scope.clj:75-77`) and a Kotlin `Set` would not answer it.
     */
    private val restrictedScopes: Any by lazy {
        hashSetFn.invoke(RESTRICTED_SCOPE)
            ?: fail("`$CLOJURE_CORE_NS/$HASH_SET_VAR` produced nil for the restricted scope set.")
    }
    private val unrestrictedScopes: Any by lazy {
        hashSetFn.invoke(ClojureRuntime.keyword(SCOPE_NS, UNRESTRICTED_SCOPE_NAME))
            ?: fail("`$CLOJURE_CORE_NS/$HASH_SET_VAR` produced nil for the unrestricted scope set.")
    }

    private val dbStep: Any by lazy { ClojureRuntime.keyword(null, "db") }
    private val testUsersStep: Any by lazy { ClojureRuntime.keyword(null, "test-users") }
    private val webServerStep: Any by lazy { ClojureRuntime.keyword(null, "web-server") }
    private val rasta: Any by lazy { ClojureRuntime.keyword(null, "rasta") }

    // ==============================================================================================
    // Region 2 -- callback adapters and the non-vacuity box.
    // ==============================================================================================

    /**
     * A one-slot box around a callback's result.
     *
     * Without it, a bridge wrapper that returned `nil` and one that never invoked the callback at all
     * would be indistinguishable -- and the second is a real failure mode: a test that asserted
     * nothing while reporting success. A non-null box coming back is the proof the body ran.
     */
    private class Boxed<out T>(val value: T)

    /** Adapts a one-argument Kotlin body to the `IFn` a context-taking bridge wrapper invokes. */
    private class Callback<out T>(private val body: (Any?) -> T) : AFn() {
        override fun invoke(argument: Any?): Any = Boxed(body(argument))
    }

    /** Adapts a zero-argument Kotlin body to the `IFn` a thunk-taking bridge wrapper invokes. */
    private class Thunk<out T>(private val body: () -> T) : AFn() {
        override fun invoke(): Any = Boxed(body())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unbox(result: Any?, what: String): T =
        (result as? Boxed<T>)?.value
            ?: fail(
                "`$what` returned ${render(result)} rather than the callback's boxed value, so the callback " +
                    "did not run.",
            )

    // ==============================================================================================
    // Region 3 -- the two legs.
    // ==============================================================================================

    /** Which implementation a dispatch went through. Only the mounted leaf differs. */
    private enum class Leg(val label: String) {
        RETAINED("retained"),
        PORTED("ported"),
    }

    /** What the mounted handler answered, before the middleware onion saw it. */
    private class InnerRecord {
        val responses = mutableListOf<Any?>()
        val raised = mutableListOf<Any?>()
    }

    /**
     * Per-dispatch inner observations.
     *
     * A `ThreadLocal` rather than a field because the probe is baked into a stack built once and
     * reused: the recorder has to be per dispatch, not per stack. Dispatch is synchronous on the
     * calling thread, so the value the probe reads is always the one the caller installed.
     */
    private val currentInner = ThreadLocal<InnerRecord?>()

    /**
     * The transparent observer between `+auth` and the mounted leaf.
     *
     * It changes nothing: the request is passed through untouched, the host's own `respond` and
     * `raise` are invoked with exactly what the leaf produced, and a throw is re-thrown unchanged.
     * Its only effect is to record what the leaf did, which is what lets three outcomes be told
     * apart that the outer boundary conflates:
     *
     *  - the leaf DECLINED -- `(respond nil)` -- and the host answered;
     *  - the leaf answered;
     *  - the leaf was never reached, because `+auth` refused or the host answered above the route map.
     *
     * A throw is recorded as well as re-thrown, because the two legs deliver a refusal differently and
     * both count as "the leaf was reached": the retained handler throws `ex-info` synchronously
     * (`src/metabase/api/common.clj:171-183`) and `catch-uncaught-exceptions` converts it
     * (`src/metabase/server/middleware/exceptions.clj:71-77`), while `RingTypes.dispatch` calls
     * `raise` directly. Recording only `respond` and `raise` would have made the retained leg look
     * unreached on every 400, 403 and 404.
     */
    private inner class Probe(private val delegate: IFn) : AFn() {
        override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? {
            val record = currentInner.get()
            val respondFn = respond as? IFn
                ?: fail("The host passed ${render(respond)} as `respond`; Ring passes a function.")
            val raiseFn = raise as? IFn
                ?: fail("The host passed ${render(raise)} as `raise`; Ring passes a function.")
            val observedRespond = object : AFn() {
                override fun invoke(response: Any?): Any? {
                    record?.responses?.add(response)
                    return respondFn.invoke(response)
                }
            }
            val observedRaise = object : AFn() {
                override fun invoke(throwable: Any?): Any? {
                    record?.raised?.add(throwable)
                    return raiseFn.invoke(throwable)
                }
            }
            try {
                return delegate.invoke(request, observedRespond, observedRaise)
            } catch (throwable: Throwable) {
                record?.raised?.add(throwable)
                throw throwable
            }
        }
    }

    /**
     * The retained leaf: the combined Ring handler of `metabase.bookmarks.api`.
     *
     * `(api.macros/ns-handler 'metabase.bookmarks.api)` is precisely what
     * `src/metabase/api_routes/routes.clj:158-160` applies to the symbol at `:187` when the rollback
     * switch selects Clojure, so this leg is the retained implementation as the router mounts it --
     * including `defendpoint`'s own middleware, which is where the automatic OAuth scope check lives.
     */
    private fun retainedLeaf(): IFn {
        ClojureRuntime.require(RETAINED_BOOKMARKS_NS)
        val handler = nsHandlerFn.invoke(ClojureRuntime.symbol(null, RETAINED_BOOKMARKS_NS))
        return handler as? IFn
            ?: fail("`$API_MACROS_NS/$NS_HANDLER_VAR` returned ${render(handler)} for `$RETAINED_BOOKMARKS_NS`.")
    }

    /** The ported leaf, mounted exactly as `src/metabase/api_routes/routes.clj:188` mounts it. */
    private fun portedLeaf(): IFn = RingEntryPoint.ringHandler(PREFIX)

    /**
     * One composed stack. Built once per leg and reused across every scenario.
     *
     * The construction is `test/metabase/server/test_handler.clj:9-13` with a one-entry route map:
     * `make-handler` over `make-routes` over `(handlers/routes (route-map-handler {...}) not-found)`.
     * `prepare-route-map` leaves a non-symbol, non-map value alone
     * (`src/metabase/api/util/handlers.clj:42-46`), so the `+auth`-wrapped, probe-wrapped leaf is
     * mounted as it stands.
     *
     * The probe sits INSIDE `+auth`, in the position the retained route map's own composition puts
     * the namespace handler (`src/metabase/api_routes/routes.clj:158-160,186-188`). Outside it, an
     * unauthenticated request would look like a leaf that answered 401; inside it, `+auth`'s refusal
     * is visibly a refusal that never reached either implementation -- which is the fact the
     * unauthenticated scenarios assert.
     */
    private fun composeStack(leaf: IFn): IFn {
        val mounted = plusAuthFn.invoke(Probe(leaf)) as? IFn
            ?: fail("`$ROUTES_COMMON_NS/$PLUS_AUTH_VAR` did not return a Ring handler.")
        val routeMap = hashMapFn.invoke(PREFIX, mounted)
        val apiRoutes = routesFn.invoke(routeMapHandlerFn.invoke(routeMap), notFoundHandler)
        return makeHandlerFn.invoke(makeRoutesFn.invoke(apiRoutes)) as? IFn
            ?: fail("`$SERVER_CORE_NS/$MAKE_HANDLER_VAR` did not return a Ring handler.")
    }

    private val retainedStack: IFn by lazy { composeStack(retainedLeaf()) }
    private val portedStack: IFn by lazy { composeStack(portedLeaf()) }

    private fun stackFor(leg: Leg): IFn = when (leg) {
        Leg.RETAINED -> retainedStack
        Leg.PORTED -> portedStack
    }

    // ==============================================================================================
    // Region 4 -- harness bring-up.
    // ==============================================================================================

    /**
     * Bring up the retained harness, warm the two caches whose first use must not happen inside a
     * fixture transaction, and prove both stacks are live.
     *
     * Four steps, each load-bearing:
     *
     *  - `require` of `metabase.test` and `metabase.test.util` FIRST, and not merely because the
     *    vars below live there. `metabase.test.initialize` on its own does not pull the
     *    authentication-provider namespaces in, and `:test-users` inserts a
     *    `:model/AuthIdentity` row with `:provider "password"` -- whose `before-insert` dispatches on
     *    a multimethod nothing has registered yet, so initialization dies with
     *    `No matching validate method for dispatch value :provider/password`. Requiring the
     *    aggregate test namespace registers it, which is why both sibling classes do the same.
     *  - `initialize-if-needed! :db :test-users :web-server` -- Liquibase-creates the application
     *    database and the test users, and completes the initialization status that
     *    `api-handler` requires before it will pass anything through
     *    (`src/metabase/server/routes.clj:91-100`).
     *  - one bridge call, which warms the session tokens OUTSIDE any fixture (the bridge's
     *    `ensure-harness!` does it), so a token whose backing `:model/Session` row was inserted
     *    inside a fixture -- and therefore deleted when that fixture returned -- cannot be cached as
     *    valid.
     *  - `metabase.test/id`, which materializes the `test-data` database the `:model/Card`
     *    `with-temp` defaults resolve (`test/metabase/test/util.clj:117-123`). Left to the first
     *    card fixture it would be created inside that fixture's scope, and every later
     *    fixture would pay for it again.
     */
    @BeforeAll
    fun bringUpTheRetainedHarness() {
        ClojureRuntime.require(TEST_NS)
        ClojureRuntime.require(TEST_UTIL_NS)
        initializeIfNeededFn.invoke(dbStep, testUsersStep, webServerStep)
        val warmed: Boolean =
            unbox(sessionPrincipalFn.invoke(rasta, Thunk { true }), "$BRIDGE_NS/$SESSION_PRINCIPAL_VAR")
        assertTrue(warmed, "The bridge did not run its callback, so the session tokens are not warm.")
        testDataIdFn.invoke()
        Leg.entries.forEach { leg ->
            stackFor(leg)
        }
    }

    /** `:rasta`'s session token, fetched once, outside every fixture transaction. */
    private val rastaToken: String by lazy {
        usernameToTokenFn.invoke(rasta) as? String
            ?: fail("`$TEST_USERS_NS/$USERNAME_TO_TOKEN_VAR` did not return a session token String for :rasta.")
    }

    /** `:rasta`'s user id -- the value every `user_id` in a response must equal. */
    private val rastaId: Long by lazy { requireInteger(userToIdFn.invoke(rasta), ":rasta's user id") }

    // ==============================================================================================
    // Region 5 -- requests.
    // ==============================================================================================

    /**
     * A Ring request in the shape `build-mock-request` produces
     * (`test/metabase/test/http_client.clj:366-395`): `:accept`, `:headers` with a lower-cased
     * `content-type` and the session header, `:query-string`, `:remote-addr`, `:request-method` and an
     * absolute `:uri` -- and `:body` as a `ByteArrayInputStream` only when there is one, which is what
     * lets `wrap-json-body` decode it and hand a `PersistentArrayMap` to whichever leaf is mounted.
     *
     * No `:path-info`: the host computes it. See the file header.
     *
     * @param method lower-case Ring method name, e.g. `get`, `post`, `put`, `delete`, `head`.
     * @param uri absolute request URI, e.g. `/api/bookmark/card/42`.
     * @param session session token, or `null` for an unauthenticated caller -- in which case the
     *   header is OMITTED rather than present-and-null, so `wrap-session-key` finds nothing at all.
     * @param json request entity as JSON text, or `null` for a bodiless request.
     */
    private fun request(method: String, uri: String, session: String?, json: String? = null): Any {
        val headerPairs = mutableListOf<Any?>(CONTENT_TYPE_HEADER, JSON_CONTENT_TYPE)
        if (session != null) {
            headerPairs += SESSION_HEADER
            headerPairs += session
        }
        val pairs = mutableListOf<Any?>(
            acceptKey, "json",
            headersKey, applyFn.invoke(hashMapFn, headerPairs),
            queryStringKey, "",
            remoteAddrKey, "127.0.0.1",
            requestMethodKey, ClojureRuntime.keyword(null, method),
            uriKey, uri,
        )
        if (json != null) {
            pairs += bodyKey
            pairs += ByteArrayInputStream(json.toByteArray(StandardCharsets.UTF_8))
        }
        return applyFn.invoke(hashMapFn, pairs)
            ?: fail("`$CLOJURE_CORE_NS/$HASH_MAP_VAR` produced nil for a $method $uri request.")
    }

    private fun targetUri(kind: String, id: Any): String = "$URI_ROOT/$kind/$id"

    // ==============================================================================================
    // Region 6 -- dispatch and capture.
    // ==============================================================================================

    /** What a client would see, plus what the mounted handler answered before the onion. */
    private class Capture(
        val leg: Leg,
        /** True when the mounted handler answered `nil` -- it declined and the host answered. */
        val declined: Boolean,
        /** False when the request never reached the mounted handler at all. */
        val reachedLeaf: Boolean,
        val status: Long,
        val headers: Map<String, String>,
        /** The response entity as text, or `null` when there was none. */
        val text: String?,
        /** The entity parsed as JSON when the response said JSON, otherwise the text, else `null`. */
        val body: Any?,
        val bodyKind: String,
    )

    /**
     * Drive one request through one leg, on the calling thread, and capture everything.
     *
     * The three-arity Ring contract is honoured directly: one `respond` or one `raise`, never both and
     * never twice. A `raise` reaching this outermost `raise` is a harness failure rather than a
     * comparable outcome -- `catch-api-exceptions` is inside the onion and is supposed to have
     * converted it -- so it is reported with the throwable rather than folded into a response.
     */
    private fun dispatch(leg: Leg, request: Any): Capture {
        val inner = InnerRecord()
        val responses = mutableListOf<Any?>()
        val raised = mutableListOf<Any?>()
        currentInner.set(inner)
        try {
            stackFor(leg).invoke(
                request,
                object : AFn() {
                    override fun invoke(response: Any?): Any? {
                        responses.add(response)
                        return response
                    }
                },
                object : AFn() {
                    override fun invoke(throwable: Any?): Any? {
                        raised.add(throwable)
                        return throwable
                    }
                },
            )
        } finally {
            currentInner.remove()
        }
        if (raised.isNotEmpty()) {
            val first = raised.first()
            val message = (first as? Throwable)?.let { "${it.javaClass.name}: ${it.message}" } ?: render(first)
            fail("The ${leg.label} leg raised out of the whole composed stack: $message")
        }
        if (responses.size != 1) {
            fail("The ${leg.label} leg responded ${responses.size} times; a Ring handler responds exactly once.")
        }
        if (inner.responses.isNotEmpty() && inner.raised.isNotEmpty()) {
            fail(
                "The ${leg.label} leg's mounted handler both answered and failed. A Ring handler does " +
                    "one or the other: ${render(inner.responses.first())} / ${render(inner.raised.first())}",
            )
        }
        return capture(leg, inner, responses.single())
    }

    private fun capture(leg: Leg, inner: InnerRecord, response: Any?): Capture {
        val reachedLeaf = inner.responses.isNotEmpty() || inner.raised.isNotEmpty()
        val declined = inner.responses.size == 1 && inner.responses.single() == null
        val status = requireInteger(ringValue(response, statusKey), "${leg.label} response :status")
        val headers = readHeaders(leg, ringValue(response, headersKey))
        val text = readBody(leg, ringValue(response, bodyKey))
        val contentType = headers["content-type"]
        val isJson = contentType?.startsWith(JSON_CONTENT_TYPE) == true
        val body: Any?
        val bodyKind: String
        when {
            text == null -> {
                body = null
                bodyKind = "absent"
            }
            // An empty entity is not JSON, whatever the `Content-Type` says: `add-content-type` labels
            // every API response `application/json` (`src/metabase/server/middleware/misc.clj`), and
            // the host's CORS pre-flight answers with `:body ""` at
            // `src/metabase/server/routes.clj:121`. Handing that to a strict JSON reader would abort
            // the harness on a response both legs produce identically.
            text.isBlank() -> {
                body = text
                bodyKind = "empty"
            }
            isJson -> {
                body = jsonDecodeFn.invoke(text)
                bodyKind = "json"
            }
            else -> {
                body = text
                bodyKind = "text"
            }
        }
        return Capture(leg, declined, reachedLeaf, status, headers, text, body, bodyKind)
    }

    /** Response headers, names lower-cased so two casings of one header cannot look like two headers. */
    private fun readHeaders(leg: Leg, raw: Any?): Map<String, String> {
        if (raw == null) return emptyMap()
        val map = raw as? Map<*, *>
            ?: fail("The ${leg.label} response's :headers is ${render(raw)}; Ring carries a map.")
        return map.entries.associate { (name, value) ->
            (name?.toString() ?: fail("The ${leg.label} response has a nameless header.")).lowercase() to
                value?.toString().orEmpty()
        }
    }

    /**
     * The response entity as text.
     *
     * The two legs deliver it differently and both are read here rather than normalized away: the
     * retained side's collection body has been turned into a `PipedInputStream` by
     * `wrap-streamed-json-response` (`src/metabase/server/middleware/json.clj:60-67`), and the ported
     * side's is the `ByteArray` `RingTypes` produced. A `String` body -- every plain-text refusal --
     * passes through untouched, and so does any other `CharSequence`, which is what a deferred i18n
     * string is once `wrap-streamed-json-response` has declined to treat it as a collection.
     *
     * Anything else is a shape neither leg is supposed to produce, so it fails loudly rather than
     * being coerced: a `toString` fallback here would turn an unexpected body into text on BOTH legs
     * and the comparison would pass while nobody knew what had been compared.
     */
    private fun readBody(leg: Leg, raw: Any?): String? = when (raw) {
        null -> null
        is String -> raw
        is ByteArray -> String(raw, StandardCharsets.UTF_8)
        is InputStream -> raw.use { String(it.readBytes(), StandardCharsets.UTF_8) }
        is CharSequence -> raw.toString()
        else -> fail("The ${leg.label} response's :body is ${render(raw)}, which is neither text, bytes nor a stream.")
    }

    private fun ringValue(map: Any?, key: Any): Any? = when (map) {
        null -> null
        is ILookup -> map.valAt(key)
        else -> getFn.invoke(map, key)
    }

    // ==============================================================================================
    // Region 7 -- the three treatments.
    // ==============================================================================================

    /**
     * The headers AAP 0.10.2 compares: `Content-Type`, plus any `Cache-Control` or `X-`prefixed
     * header the composed stack sets.
     *
     * `Date`, `Content-Length` and `Server` are excluded because the AAP excludes them. Three more
     * are excluded for a reason of this harness's own, stated so the exclusion is not mistaken for
     * the AAP's: `Last-Modified` is `(t/zoned-date-time)` at response time
     * (`src/metabase/server/middleware/security.clj:54`), `Content-Security-Policy` embeds a
     * per-request nonce (`:594`), and `Set-Cookie` carries a random browser id. All three differ
     * between two runs of the SAME leg, so comparing them would measure the clock rather than the
     * port. None of the three is `Cache-Control`, `Content-Type` or `X-`prefixed, so the allow-list
     * already excludes them; the filter states them anyway so a future reader does not have to
     * re-derive why they are absent.
     */
    private fun allowListedHeaders(capture: Capture): Map<String, String> =
        capture.headers.filterKeys { name ->
            (name == "content-type" || name == "cache-control" || name.startsWith("x-")) &&
                name != "x-frame-options-nonce"
        }

    /** A response reduced to what the cross-leg comparison is allowed to look at. */
    private class Normalized(
        val leg: Leg,
        val declined: Boolean,
        val reachedLeaf: Boolean,
        val status: Long,
        val headers: Map<String, String>,
        val bodyKind: String,
        val body: Any?,
        /** The raw `created_at` text, kept for the lexical step of the canonicalized treatment. */
        val createdAt: String?,
    )

    /** A capture with no relational or canonicalized field: everything about it is exact. */
    private fun exact(capture: Capture): Normalized = Normalized(
        leg = capture.leg,
        declined = capture.declined,
        reachedLeaf = capture.reachedLeaf,
        status = capture.status,
        headers = allowListedHeaders(capture),
        bodyKind = capture.bodyKind,
        body = capture.body,
        createdAt = null,
    )

    /**
     * The `GET` list: relational treatment for `item_id` and the compound `id`, exact for the rest.
     *
     * Each row is matched to its fixture item BY NAME, which is why [FixtureSpec] rejects duplicate
     * names. Then, per leg and against that leg's own fixture:
     *
     *  - `type` must be the fixture item's kind -- a per-leg assertion, so two legs agreeing on a
     *    wrong type is still a failure;
     *  - `item_id` must be the fixture entity's id;
     *  - `id` must be `"<type>-<item_id>"` OF THE SAME ROW, which is the invariant
     *    `normalize-bookmark-result` establishes (`src/metabase/bookmarks/models/bookmark.clj:52-56`).
     *
     * Only then are the two replaced with name-derived tokens. The tokens are position-independent, so
     * a leg that returned the right rows in the wrong ORDER still fails the array comparison.
     */
    private fun normalizeList(capture: Capture, fixture: FixtureContext): Normalized {
        val rows = capture.body as? List<*>
            ?: fail(
                "The ${capture.leg.label} leg's `GET $URI_ROOT` body is ${render(capture.body)} rather than a " +
                    "JSON array.",
            )
        val byName = fixture.items.associateBy { it.name }
        val normalizedRows = rows.mapIndexed { index, raw ->
            val row = asJsonObject(raw, "${capture.leg.label} row $index")
            val name = row["name"] as? String
                ?: fail("${capture.leg.label} row $index has name ${render(row["name"])} rather than a String.")
            val item = byName[name]
                ?: fail(
                    "${capture.leg.label} row $index names '$name', which is not one of this leg's fixture " +
                        "items ${byName.keys}.",
                )
            assertEquals(
                item.kind,
                row["type"],
                "${capture.leg.label} row $index ('$name') has the wrong `type` for its fixture item.",
            )
            val itemId = requireInteger(row["item_id"], "${capture.leg.label} row $index `item_id`")
            assertEquals(
                item.itemId,
                itemId,
                "${capture.leg.label} row $index ('$name') `item_id` is not this leg's fixture entity id.",
            )
            assertEquals(
                "${row["type"]}-$itemId",
                row["id"],
                "${capture.leg.label} row $index ('$name') compound `id` is not \"<type>-<item_id>\" of its own row.",
            )
            row.toMutableMap().apply {
                this["item_id"] = "<item-id:${item.kind}:$name>"
                this["id"] = "<compound-id:${item.kind}:$name>"
            }
        }
        return Normalized(
            leg = capture.leg,
            declined = capture.declined,
            reachedLeaf = capture.reachedLeaf,
            status = capture.status,
            headers = allowListedHeaders(capture),
            bodyKind = capture.bodyKind,
            body = normalizedRows,
            createdAt = null,
        )
    }

    /**
     * The `POST` row: relational for `user_id` and the item-id column, canonicalized for `id` and
     * `created_at`, exact for the key set and every JSON type.
     *
     * The row is the RAW inserted row the retained endpoint returns (`src/metabase/bookmarks/api.clj:58`)
     * and the frontend reads `bookmark.id` off (`frontend/src/metabase/api/bookmark.ts:30-35`), so its
     * complete key set is part of the contract: `id`, `user_id`, the target's item-id column, and
     * `created_at`. Nothing else may appear, which the cross-leg key-set comparison enforces, and each
     * of the four is asserted here against something other than the other leg.
     */
    private fun normalizePostRow(
        capture: Capture,
        kind: String,
        expectedItemId: Long,
        position: Int,
    ): Normalized {
        val row = asJsonObject(capture.body, "${capture.leg.label} POST response")
        val column = ITEM_ID_COLUMNS.getValue(kind)
        val surrogate = requireInteger(row["id"], "${capture.leg.label} POST row `id`")
        assertTrue(
            surrogate > 0,
            "${capture.leg.label} POST row `id` is $surrogate; a generated key read back from the " +
                "database is positive.",
        )
        assertEquals(
            rastaId,
            requireInteger(row["user_id"], "${capture.leg.label} POST row `user_id`"),
            "${capture.leg.label} POST row `user_id` is not the acting principal's id.",
        )
        assertEquals(
            expectedItemId,
            requireInteger(row[column], "${capture.leg.label} POST row `$column`"),
            "${capture.leg.label} POST row `$column` is not this leg's fixture target id.",
        )
        val createdAt = row["created_at"] as? String
            ?: fail(
                "${capture.leg.label} POST row `created_at` is ${render(row["created_at"])} rather than a " +
                    "JSON string.",
            )
        val normalized = row.toMutableMap().apply {
            this["id"] = "<surrogate-id:$position>"
            this["user_id"] = "<user-id>"
            this[column] = "<item-id:$kind>"
            this["created_at"] = "<created-at>"
        }
        return Normalized(
            leg = capture.leg,
            declined = capture.declined,
            reachedLeaf = capture.reachedLeaf,
            status = capture.status,
            headers = allowListedHeaders(capture),
            bodyKind = capture.bodyKind,
            body = normalized,
            createdAt = createdAt,
        )
    }

    // ==============================================================================================
    // Region 8 -- the comparison.
    // ==============================================================================================

    /**
     * Compare the two legs and fail with every difference found, each naming the field it is in.
     *
     * Differences are accumulated rather than short-circuited: one run reports the whole divergence
     * instead of its first field, which is what makes a failure actionable without re-running.
     *
     * @param expectedStatus the status the RETAINED contract requires. Asserted on BOTH legs
     *   independently of the comparison, so two legs that broke identically fail here rather than
     *   agreeing quietly.
     */
    private fun compare(case: String, expectedStatus: Long, retained: Normalized, ported: Normalized) {
        assertEquals(expectedStatus, retained.status, "$case: the retained leg's status.")
        assertEquals(expectedStatus, ported.status, "$case: the ported leg's status.")
        val differences = mutableListOf<String>()
        if (retained.declined != ported.declined) {
            differences += "declined: retained=${retained.declined}, ported=${ported.declined} " +
                "(a declined request is answered by the host; an answered one by the module)"
        }
        if (retained.reachedLeaf != ported.reachedLeaf) {
            differences += "reached-leaf: retained=${retained.reachedLeaf}, ported=${ported.reachedLeaf}"
        }
        if (retained.status != ported.status) {
            differences += "status: retained=${retained.status}, ported=${ported.status}"
        }
        if (retained.bodyKind != ported.bodyKind) {
            differences += "body kind: retained=${retained.bodyKind}, ported=${ported.bodyKind}"
        }
        compareHeaders(retained.headers, ported.headers, differences)
        compareCreatedAt(retained.createdAt, ported.createdAt, differences)
        diff("body", retained.body, ported.body, differences)
        if (differences.isNotEmpty()) {
            fail(
                buildString {
                    append("$case: the two legs diverged in ${differences.size} place(s):")
                    differences.forEach { append("\n  - ").append(it) }
                    append("\n  retained body: ").append(render(retained.body))
                    append("\n  ported   body: ").append(render(ported.body))
                },
            )
        }
    }

    private fun compareHeaders(
        retained: Map<String, String>,
        ported: Map<String, String>,
        differences: MutableList<String>,
    ) {
        (retained.keys + ported.keys).sorted().forEach { name ->
            val a = retained[name]
            val b = ported[name]
            if (a != b) {
                differences += "header '$name': retained=${render(a)}, ported=${render(b)}"
            }
        }
    }

    /**
     * The lexical half of `created_at`'s canonicalized treatment.
     *
     * Reducing the timestamp to "it parses, and it is recent" would let a different fractional
     * precision or a `Z`-versus-offset rendering through -- which is exactly the class of difference
     * that shipped once already. So the two legs' LEXICAL shapes are compared first: the separator,
     * the number of fractional-second digits, and the zone representation. The instant itself is not
     * compared at all, because the legs execute at two different moments; it was replaced by a token
     * in [normalizePostRow] before the structural comparison ran.
     */
    private fun compareCreatedAt(retained: String?, ported: String?, differences: MutableList<String>) {
        if (retained == null && ported == null) return
        if (retained == null || ported == null) {
            differences += "created_at: retained=${render(retained)}, ported=${render(ported)} " +
                "(one leg carried a timestamp and the other did not)"
            return
        }
        val a = timestampShape(retained)
        val b = timestampShape(ported)
        if (a != b) {
            differences += "created_at lexical shape: retained=$a ('$retained'), ported=$b ('$ported')"
        }
    }

    /**
     * The lexical shape of a timestamp, as a comparable description.
     *
     * Deliberately structural rather than a regular-expression match against one expected format: the
     * column is `timestamp with time zone` on PostgreSQL and H2 and a naive `timestamp(6)` on MySQL
     * (AAP 0.4.2), so the shape legitimately differs BETWEEN ENGINES while having to be identical
     * BETWEEN LEGS on any one of them.
     *
     * The fractional second is described by its PRECISION CLASS rather than by its digit count, and
     * that is a correction the first run of this harness forced rather than a softening. The
     * serializer suppresses trailing zeros -- one leg produced `...45.61191Z` and the other
     * `...45.694269Z` for the same microsecond-precision column -- so the digit count is a property of
     * the microseconds that happened to be stored, not of the format, and comparing it would fail
     * roughly one run in ten for a reason that has nothing to do with the port. The class is what the
     * column's `timestamp(6)` precision actually fixes, and it still fails on every difference that
     * matters: a nanosecond fraction, no fraction at all, a space separator, an offset where the other
     * leg sends `Z`, or a differently-sized date or time field.
     */
    private fun timestampShape(raw: String): String {
        val separator = when {
            raw.contains('T') -> "T"
            raw.contains(' ') -> "space"
            else -> "none"
        }
        val datePart = raw.substringBefore('T').substringBefore(' ')
        val rest = raw.removePrefix(datePart).drop(if (separator == "none") 0 else 1)
        val zone = when {
            rest.endsWith("Z") -> "Z"
            rest.length >= 6 && (rest[rest.length - 6] == '+' || rest[rest.length - 6] == '-') -> "offset-hh:mm"
            rest.length >= 5 && (rest[rest.length - 5] == '+' || rest[rest.length - 5] == '-') -> "offset-hhmm"
            rest.length >= 3 && (rest[rest.length - 3] == '+' || rest[rest.length - 3] == '-') -> "offset-hh"
            else -> "none"
        }
        val timePart = when (zone) {
            "Z" -> rest.dropLast(1)
            "offset-hh:mm" -> rest.dropLast(6)
            "offset-hhmm" -> rest.dropLast(5)
            "offset-hh" -> rest.dropLast(3)
            else -> rest
        }
        val digits = if (timePart.contains('.')) timePart.substringAfter('.').length else 0
        val precision = when {
            digits == 0 -> "whole-second"
            digits <= 6 -> "sub-second<=micro"
            else -> "sub-second>micro"
        }
        return "date=${datePart.length} sep=$separator time=${timePart.substringBefore('.').length} " +
            "precision=$precision zone=$zone"
    }

    /** JSON type categories. The integer/decimal split is deliberate: `1` and `1.0` are not the same. */
    private enum class JsonType { OBJECT, ARRAY, STRING, INTEGER, DECIMAL, BOOLEAN, NULL, UNKNOWN }

    private fun jsonType(value: Any?): JsonType = when (value) {
        null -> JsonType.NULL
        is Map<*, *> -> JsonType.OBJECT
        is List<*> -> JsonType.ARRAY
        is String -> JsonType.STRING
        is Boolean -> JsonType.BOOLEAN
        is Long, is Int, is Short, is Byte, is java.math.BigInteger -> JsonType.INTEGER
        is Double, is Float, is java.math.BigDecimal -> JsonType.DECIMAL
        else -> JsonType.UNKNOWN
    }

    /**
     * The structural comparison: key sets, JSON types, values and array order, recursively.
     *
     * Nothing is coerced into agreement. A missing key, an extra key, a renamed key, a changed JSON
     * type and a reordered array are each reported at their own path, which is what makes a failure
     * message say which field diverged rather than that something did.
     */
    private fun diff(path: String, retained: Any?, ported: Any?, differences: MutableList<String>) {
        val typeA = jsonType(retained)
        val typeB = jsonType(ported)
        if (typeA != typeB) {
            differences += "$path: retained is $typeA ${render(retained)}, ported is $typeB ${render(ported)}"
            return
        }
        when (typeA) {
            JsonType.OBJECT -> {
                val a = asJsonObject(retained, "retained $path")
                val b = asJsonObject(ported, "ported $path")
                val onlyRetained = a.keys - b.keys
                val onlyPorted = b.keys - a.keys
                if (onlyRetained.isNotEmpty()) {
                    differences += "$path: keys present only in the retained response: ${onlyRetained.sorted()}"
                }
                if (onlyPorted.isNotEmpty()) {
                    differences += "$path: keys present only in the ported response: ${onlyPorted.sorted()}"
                }
                (a.keys intersect b.keys).sorted().forEach { key ->
                    diff("$path.$key", a[key], b[key], differences)
                }
            }
            JsonType.ARRAY -> {
                val a = retained as List<*>
                val b = ported as List<*>
                if (a.size != b.size) {
                    differences += "$path: retained has ${a.size} element(s), ported has ${b.size}"
                }
                (0 until minOf(a.size, b.size)).forEach { index ->
                    diff("$path[$index]", a[index], b[index], differences)
                }
            }
            JsonType.INTEGER -> {
                val a = (retained as Number).toLong()
                val b = (ported as Number).toLong()
                if (a != b) differences += "$path: retained=$a, ported=$b"
            }
            JsonType.UNKNOWN -> {
                differences += "$path: value type ${retained?.javaClass?.name} is not a JSON type; " +
                    "the body was not parsed as JSON"
            }
            else -> {
                if (retained != ported) {
                    differences += "$path: retained=${render(retained)}, ported=${render(ported)}"
                }
            }
        }
    }

    private fun asJsonObject(value: Any?, what: String): Map<String, Any?> {
        val map = value as? Map<*, *> ?: fail("$what is ${render(value)} rather than a JSON object.")
        return map.entries.associate { (key, entryValue) ->
            (key as? String ?: key?.toString() ?: fail("$what has a null key")) to entryValue
        }
    }

    private fun requireInteger(value: Any?, what: String): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is java.math.BigInteger -> value.toLong()
        else -> fail("$what is ${render(value)} rather than an integer.")
    }

    private fun render(value: Any?): String {
        val rendered = when (value) {
            null -> "nil"
            is String -> "\"$value\""
            else -> value.toString()
        }
        return if (rendered.length <= MAX_RENDERED_LENGTH) {
            rendered
        } else {
            rendered.take(MAX_RENDERED_LENGTH) + "... (${rendered.length} chars)"
        }
    }

    // ==============================================================================================
    // Region 9 -- fixtures.
    // ==============================================================================================

    /**
     * One item of the `GET` fixture, in the form the bridge accepts.
     *
     * `createdAtOffset` is seconds subtracted from a fixed base, and every spec in one fixture needs
     * its own: the list query's secondary sort is `created_at DESC`, and on PostgreSQL a default
     * `now()` is the transaction's start time -- identical for every row -- which would make that
     * sort a tie whose resolution is the engine's business rather than the query's.
     */
    private class FixtureSpec(
        val kind: String,
        val name: String,
        val createdAtOffset: Long,
        val ordering: Long? = null,
        val description: String? = null,
        val display: String? = null,
        val cardType: String? = null,
        val authorityLevel: String? = null,
        val remoteSynced: Boolean? = null,
        val archived: Boolean = false,
    ) {
        fun toBridgeMap(): Map<String, Any?> = buildMap {
            put("kind", kind)
            put("name", name)
            put("created-at-offset", createdAtOffset)
            ordering?.let { put("ordering", it) }
            description?.let { put("description", it) }
            display?.let { put("display", it) }
            cardType?.let { put("card-type", it) }
            authorityLevel?.let { put("authority-level", it) }
            remoteSynced?.let { put("remote-synced", it) }
            put("archived", archived)
        }
    }

    private class FixtureItem(
        val kind: String,
        val name: String,
        val itemId: Long,
        val ordering: Long?,
        val archived: Boolean,
    )

    private class FixtureContext(val userId: Long, val items: List<FixtureItem>)

    /**
     * Build a `GET /api/bookmark` fixture for `:rasta`, run [body] inside it, and roll everything back.
     *
     * The fixture is built once per LEG, so each leg gets its own entity ids -- the whole reason the
     * relational treatment exists.
     */
    private fun <T> withListFixture(specs: List<FixtureSpec>, body: (FixtureContext) -> T): T {
        require(specs.map { it.name }.toSet().size == specs.size) {
            "Fixture names must be unique: the `GET` comparison matches each response row to its " +
                "fixture item by name."
        }
        return assertingNothingCommitted("the list fixture ${specs.map { it.kind }}") {
            unbox(
                listFixtureFn.invoke(
                    rasta,
                    specs.map { it.toBridgeMap() },
                    Callback { raw -> body(readFixtureContext(raw)) },
                ),
                "$BRIDGE_NS/$LIST_FIXTURE_VAR",
            )
        }
    }

    /**
     * The acting user's bookmark and ordering row counts, per model, read **now**.
     *
     * Issued outside any fixture transaction, so an uncommitted row is invisible and a committed one
     * is not. That asymmetry is the whole measurement: it is what makes
     * [assertingNothingCommitted] able to tell a rolled-back fixture from a persisted one.
     */
    private fun ownedRowCounts(): Map<String, Long> =
        OWNED_MODELS.associateWith { model ->
            requireInteger(
                countFn.invoke(ClojureRuntime.keyword("model", model), userIdKey, rastaId),
                "the row count of :model/$model for the acting user",
            )
        }

    /**
     * Run `body` and assert it committed no bookmark row.
     *
     * Every fixture in this file is meant to disappear when its callback returns -- AAP 0.10.2 asks
     * for "its own freshly created fixture" per leg, which is only true if the previous one is gone.
     * A fixture that committed instead would not fail here; it would fail somewhere else entirely,
     * in the next test in the JVM that reads `GET /api/bookmark`, because that query is scoped by
     * user and by nothing else. Asserting it at the fixture is what keeps the diagnosis attached to
     * the cause: it names the fixture, and the per-model counts say which table grew.
     *
     * The two writers this brackets are different mechanisms and both are checked: the list fixture
     * opens its own rollback-only transaction, and the target fixture inherits `with-temp`'s
     * (`test/metabase/test/redefs.clj:26-29`). A leg's own writes -- the module's `POST` insert, its
     * ordering replacement, the retained implementation's -- land inside whichever of the two is in
     * effect, because `AppDbDataSource` joins the ambient connection
     * (`backend/clojure-compat/src/main/kotlin/metabase/compat/AppDbDataSource.kt:265-267`), so this
     * covers them too.
     */
    private fun <T> assertingNothingCommitted(what: String, body: () -> T): T {
        val before = ownedRowCounts()
        val result = body()
        val after = ownedRowCounts()
        assertEquals(
            before,
            after,
            "$what committed rows that outlived it. Bookmark rows the acting user owns must be gone " +
                "once the fixture returns, or every later `GET /api/bookmark` in this JVM reads them. " +
                "Counts per model, before and after:",
        )
        return result
    }

    private fun readFixtureContext(raw: Any?): FixtureContext {
        val userId = requireInteger(ringValue(raw, "user-id"), "the fixture's user-id")
        assertEquals(rastaId, userId, "The fixture built its rows for a different user than the caller.")
        val items = ringValue(raw, "items") as? List<*>
            ?: fail("The fixture context's `items` is ${render(ringValue(raw, "items"))} rather than a list.")
        return FixtureContext(
            userId = userId,
            items = items.map { item ->
                FixtureItem(
                    kind = ringValue(item, "kind") as? String ?: fail("A fixture item has no kind."),
                    name = ringValue(item, "name") as? String ?: fail("A fixture item has no name."),
                    itemId = requireInteger(ringValue(item, "item-id"), "a fixture item's item-id"),
                    ordering = (ringValue(item, "ordering") as? Number)?.toLong(),
                    archived = ringValue(item, "archived") == true,
                )
            },
        )
    }

    /**
     * Build a single-item permission fixture through the bridge and run [body] inside it.
     *
     * This is the create path's fixture: [do-with-target-fixture] creates the ITEM and never a
     * bookmark row, and its states are the ones AAP 0.9.1.1 enumerates. `target-absent` creates
     * nothing and hands back an id one past the model's maximum, which is how the 404 case gets an
     * id that resolves to no row without deleting one.
     */
    private fun <T> withTargetFixture(kind: String, state: String, body: (Long) -> T): T =
        assertingNothingCommitted("the $kind/$state target fixture") {
            unbox(
                targetFixtureFn.invoke(
                    kind,
                    state,
                    Callback { ctx ->
                        body(requireInteger(ringValue(ctx, "target-id"), "the fixture's target-id"))
                    },
                ),
                "$BRIDGE_NS/$TARGET_FIXTURE_VAR",
            )
        }

    // ==============================================================================================
    // Region 10 -- GET /api/bookmark
    // ==============================================================================================

    @Test
    @DisplayName("GET /api/bookmark with no bookmarks: an empty JSON array, identically")
    fun getReturnsAnEmptyArrayIdentically() {
        val normalized = Leg.entries.map { leg ->
            withListFixture(emptyList()) { fixture ->
                val capture = dispatch(leg, request("get", URI_ROOT, rastaToken))
                assertEquals(
                    emptyList<Any?>(),
                    capture.body,
                    "${leg.label}: the cleared fixture must produce an empty array, not ${render(capture.body)}.",
                )
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (no bookmarks)", OK, normalized[0], normalized[1])
    }

    @Test
    @DisplayName("GET /api/bookmark with all five targets, every one ordered: same rows, same order")
    fun getReturnsEveryTargetInTheOrderingOrder() {
        // Ordering values deliberately disagree with creation order, so a leg that ignored
        // `bookmark_ordering` and fell back to `created_at DESC` would produce a different sequence.
        val specs = listOf(
            FixtureSpec(kind = "card", name = "diff card", createdAtOffset = 10, ordering = 4),
            FixtureSpec(kind = "dashboard", name = "diff dashboard", createdAtOffset = 20, ordering = 3),
            FixtureSpec(kind = "collection", name = "diff collection", createdAtOffset = 30, ordering = 2),
            FixtureSpec(kind = "document", name = "diff document", createdAtOffset = 40, ordering = 1),
            FixtureSpec(kind = "exploration", name = "diff exploration", createdAtOffset = 50, ordering = 0),
        )
        val expectedNames = listOf(
            "diff exploration",
            "diff document",
            "diff collection",
            "diff dashboard",
            "diff card",
        )
        val normalized = Leg.entries.map { leg ->
            withListFixture(specs) { fixture ->
                val capture = dispatch(leg, request("get", URI_ROOT, rastaToken))
                val names = (capture.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] }
                assertEquals(
                    expectedNames,
                    names,
                    "${leg.label}: rows must come back in ascending `bookmark_ordering.ordering`.",
                )
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (five targets, all ordered)", OK, normalized[0], normalized[1])
    }

    @Test
    @DisplayName("GET /api/bookmark with ordered and unordered rows interleaved")
    fun getInterleavesOrderedAndUnorderedRows() {
        val specs = listOf(
            FixtureSpec(kind = "card", name = "mixed ordered card", createdAtOffset = 10, ordering = 1),
            FixtureSpec(kind = "dashboard", name = "mixed ordered dashboard", createdAtOffset = 20, ordering = 0),
            FixtureSpec(kind = "collection", name = "mixed loose collection", createdAtOffset = 30),
            FixtureSpec(kind = "document", name = "mixed loose document", createdAtOffset = 40),
            FixtureSpec(kind = "exploration", name = "mixed loose exploration", createdAtOffset = 50),
        )
        // Spec order is ascending `created-at-offset`, i.e. DESCENDING `created_at`, which is the
        // secondary sort. So this is the order the unordered rows must appear in among themselves.
        val expectedLooseOrder = listOf(
            "mixed loose collection",
            "mixed loose document",
            "mixed loose exploration",
        )
        val normalized = Leg.entries.map { leg ->
            withListFixture(specs) { fixture ->
                val capture = dispatch(leg, request("get", URI_ROOT, rastaToken))
                assertOrderedAndUnorderedSubsequences(leg, capture, fixture, expectedLooseOrder)
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (ordered and unordered interleaved)", OK, normalized[0], normalized[1])
    }

    /**
     * The engine-neutral half of the interleaved case.
     *
     * The absolute interleaving is NOT asserted, because it legitimately differs by engine: the
     * ordering join's sort is `:asc-nulls-last` on PostgreSQL and H2 and plain `:asc` on MySQL, where
     * NULLs sort first (`src/metabase/bookmarks/models/bookmark.clj:172-177`). What holds on every
     * engine is that the ordered rows appear among themselves in ascending `ordering`, and the
     * unordered ones among themselves in descending `created_at` -- which is ascending fixture offset,
     * i.e. the [expectedLooseOrder] the caller supplies. Asserting both subsequences keeps the case
     * non-vacuous without pinning it to one engine.
     */
    private fun assertOrderedAndUnorderedSubsequences(
        leg: Leg,
        capture: Capture,
        fixture: FixtureContext,
        expectedLooseOrder: List<String>,
    ) {
        val byName = fixture.items.associateBy { it.name }
        val names = (capture.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] as String }
        assertEquals(
            fixture.items.map { it.name }.sorted(),
            names.sorted(),
            "${leg.label}: every fixture bookmark must appear exactly once.",
        )
        val orderings = names.mapNotNull { byName.getValue(it).ordering }
        assertEquals(
            orderings.sorted(),
            orderings,
            "${leg.label}: the rows carrying a `bookmark_ordering` row must appear in ascending `ordering`.",
        )
        assertEquals(
            expectedLooseOrder,
            names.filter { byName.getValue(it).ordering == null },
            "${leg.label}: the rows with no ordering row must appear in descending `created_at`.",
        )
    }

    @Test
    @DisplayName("GET /api/bookmark drops absent optional projections and keeps present ones")
    fun getDropsAbsentOptionalProjections() {
        val specs = listOf(
            FixtureSpec(
                kind = "card",
                name = "projections card full",
                createdAtOffset = 10,
                ordering = 0,
                description = "a described card",
                display = "area",
                cardType = "model",
            ),
            FixtureSpec(kind = "card", name = "projections card bare", createdAtOffset = 20, ordering = 1),
            FixtureSpec(
                kind = "collection",
                name = "projections collection synced",
                createdAtOffset = 30,
                ordering = 2,
                description = "a described collection",
                remoteSynced = true,
            ),
            FixtureSpec(kind = "collection", name = "projections collection bare", createdAtOffset = 40, ordering = 3),
        )
        val normalized = Leg.entries.map { leg ->
            withListFixture(specs) { fixture ->
                val capture = dispatch(leg, request("get", URI_ROOT, rastaToken))
                val rows = (capture.body as List<*>).map { asJsonObject(it, "${leg.label} row") }
                    .associateBy { it["name"] as String }
                assertEquals(
                    "a described card",
                    rows.getValue("projections card full")["description"],
                    "${leg.label}: a populated `description` must reach the wire.",
                )
                assertEquals(
                    "model",
                    rows.getValue("projections card full")["card_type"],
                    "${leg.label}: `card_type` must be the card's current `report_card.type`.",
                )
                assertEquals(
                    "area",
                    rows.getValue("projections card full")["display"],
                    "${leg.label}: a populated `display` must reach the wire.",
                )
                assertTrue(
                    "description" !in rows.getValue("projections card bare").keys,
                    "${leg.label}: a nil `description` must be DROPPED, not sent as null.",
                )
                assertEquals(
                    true,
                    rows.getValue("projections collection synced")["is_remote_synced"],
                    "${leg.label}: `is_remote_synced` must reach the wire for a remote-synced collection.",
                )
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (optional projections)", OK, normalized[0], normalized[1])
    }

    @Test
    @DisplayName("GET /api/bookmark excludes archived items of every target type")
    fun getExcludesArchivedItems() {
        val specs = TARGETS.mapIndexed { index, kind ->
            FixtureSpec(
                kind = kind,
                name = "archived $kind",
                createdAtOffset = 10L + index,
                archived = true,
            )
        } + FixtureSpec(kind = "card", name = "the one live card", createdAtOffset = 100, ordering = 0)
        val normalized = Leg.entries.map { leg ->
            withListFixture(specs) { fixture ->
                val capture = dispatch(leg, request("get", URI_ROOT, rastaToken))
                val names = (capture.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] }
                assertEquals(
                    listOf("the one live card"),
                    names,
                    "${leg.label}: every archived item must be filtered out by the five archived predicates.",
                )
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (archived items excluded)", OK, normalized[0], normalized[1])
    }

    // ==============================================================================================
    // Region 11 -- POST /api/bookmark/:model/:id
    // ==============================================================================================

    @TestFactory
    @DisplayName("POST /api/bookmark/:model/:id returns the raw inserted row, for all five targets")
    fun postReturnsTheRawInsertedRow(): List<DynamicNode> =
        TARGETS.mapIndexed { position, kind ->
            DynamicTest.dynamicTest("POST $kind") {
                val normalized = Leg.entries.map { leg ->
                    withTargetFixture(kind, "collection-read-granted") { targetId ->
                        val capture = dispatch(leg, request("post", targetUri(kind, targetId), rastaToken))
                        assertEquals(
                            setOf("id", "user_id", ITEM_ID_COLUMNS.getValue(kind), "created_at"),
                            asJsonObject(capture.body, "${leg.label} POST body").keys,
                            "${leg.label}: the POST row's complete key set is part of the contract.",
                        )
                        normalizePostRow(capture, kind, targetId, position)
                    }
                }
                compare("POST ${targetUri(kind, ":id")}", OK, normalized[0], normalized[1])
            }
        }

    @TestFactory
    @DisplayName("POST /api/bookmark/:model/:id twice: 400 `Bookmark already exists`, for all five targets")
    fun postRejectsADuplicateForEveryTarget(): List<DynamicNode> =
        TARGETS.map { kind ->
            DynamicTest.dynamicTest("POST $kind twice") {
                val normalized = Leg.entries.map { leg ->
                    withTargetFixture(kind, "collection-read-granted") { targetId ->
                        val first = dispatch(leg, request("post", targetUri(kind, targetId), rastaToken))
                        assertEquals(
                            OK,
                            first.status,
                            "${leg.label}: the first POST must succeed, or the second is not a duplicate.",
                        )
                        val second = dispatch(leg, request("post", targetUri(kind, targetId), rastaToken))
                        assertEquals(
                            "Bookmark already exists",
                            second.body,
                            "${leg.label}: the duplicate body is the retained message, as plain text.",
                        )
                        exact(second)
                    }
                }
                compare("POST ${targetUri(kind, ":id")} (duplicate)", BAD_REQUEST, normalized[0], normalized[1])
            }
        }

    /**
     * A token carrying restricted scopes: the two legs now answer identically on every row,
     * including the two that used to diverge.
     *
     * **This factory replaces a pinned divergence.** Until the published operation grammar carried
     * parameter patterns, `ScopeGuard` parsed the same `OPERATIONS` strings the module does but saw
     * only `{model}` and `{id}` -- so it matched `POST /bogus/1`, applied `ensure-scopes-checked`,
     * and that middleware answered **403** before the module was ever asked whether it owns the
     * request (`src/metabase/api/macros/scope.clj:61-82`), where the retained router matches no route
     * at all, runs no per-endpoint middleware, and lets the host answer **404**. That was
     * `backend/bookmarks/PARITY.md` §10.9, and this factory used to assert it as a divergence. The
     * module now publishes each parameter's pattern in the operation that owns it, both matchers read
     * it from there, and the two legs agree -- so what is asserted here is ordinary cross-leg
     * equality, on the same five rows, with no per-leg exception left anywhere in the file.
     *
     * The five rows are kept together because between them they bound the control rather than sample
     * it: two paths whose parameters the route regex refuses, which must be **declined** by both
     * legs even for a restricted token; a genuinely matched operation, which must be **refused for
     * scope** by both, so that narrowing the guard until nothing matches would fail here rather than
     * look like a fix; a path outside the grammar altogether; and the `::unrestricted` sentinel every
     * session and unscoped JWT carries (`src/metabase/api/macros/scope.clj:74-78`), which is why no
     * ordinary caller could observe the old divergence in the first place.
     *
     * `:token-scopes` is set on the request map directly, which is faithful: `merge-current-user-info`
     * merges the request FIRST and session info carries no `:token-scopes`
     * (`src/metabase/server/middleware/session.clj:345-364`), so the key a bearer token would have
     * installed survives authentication exactly as it does in production.
     */
    @TestFactory
    @DisplayName("A restricted-scope token is treated identically on both legs, parameter patterns included")
    fun aRestrictedTokenIsTreatedIdenticallyOnBothLegs(): List<DynamicNode> =
        listOf(
            ScopeCase(
                label = "POST with a model the route regex refuses is declined, not scope-refused",
                method = "post",
                uri = "$URI_ROOT/bogus/1",
                restricted = true,
                expectedStatus = NOT_FOUND,
            ),
            ScopeCase(
                label = "DELETE with an id the route regex refuses is declined, not scope-refused",
                method = "delete",
                uri = "$URI_ROOT/card/0",
                restricted = true,
                expectedStatus = NOT_FOUND,
            ),
            ScopeCase(
                label = "GET on a matched operation is scope-checked identically",
                method = "get",
                uri = URI_ROOT,
                restricted = true,
                expectedStatus = FORBIDDEN,
            ),
            ScopeCase(
                label = "a path outside the guard's grammar is declined identically",
                method = "post",
                uri = "$URI_ROOT/card/1/extra",
                restricted = true,
                expectedStatus = NOT_FOUND,
            ),
            ScopeCase(
                label = "an unrestricted token is unaffected on both legs",
                method = "post",
                uri = "$URI_ROOT/bogus/1",
                restricted = false,
                expectedStatus = NOT_FOUND,
            ),
        ).map { case ->
            DynamicTest.dynamicTest(case.label) {
                val normalized = Leg.entries.associateWith { leg -> scopedOutcome(leg, case) }
                compare(
                    "${case.method.uppercase()} ${case.uri} (${case.label})",
                    case.expectedStatus,
                    normalized.getValue(Leg.RETAINED),
                    normalized.getValue(Leg.PORTED),
                )
            }
        }

    /**
     * One leg of one [ScopeCase]: dispatched with `:token-scopes` installed, asserted against the
     * status the row records, and returned normalized for the cross-leg comparison.
     *
     * The status is asserted per leg as well as across legs, because two legs agreeing on the wrong
     * answer is the failure this whole file exists to catch: were the guard widened again, both a
     * 403 here and the cross-leg comparison would still agree with each other while disagreeing with
     * the retained router -- so the per-leg expectation is what names the regression, and the
     * body assertions below are what stop a permission 403 or a Kotlin-invented 404 passing for the
     * host's own answer.
     */
    private fun scopedOutcome(leg: Leg, case: ScopeCase): Normalized {
        val scopes = if (case.restricted) restrictedScopes else unrestrictedScopes
        return withListFixture(emptyList()) {
            val scoped = assocFn.invoke(request(case.method, case.uri, rastaToken), tokenScopesKey, scopes)
                ?: fail("`$CLOJURE_CORE_NS/$ASSOC_VAR` produced nil for ${case.label}.")
            val capture = dispatch(leg, scoped)
            assertEquals(
                case.expectedStatus,
                capture.status,
                "${case.label}: the ${leg.label} leg answered ${capture.status} with " +
                    "${render(capture.text)}. Both legs must answer ${case.expectedStatus} here: a route " +
                    "parameter the retained regex refuses is DECLINED on both sides, because the module " +
                    "publishes that pattern in its operations and compat's ScopeGuard holds the request to " +
                    "it -- see backend/bookmarks/PARITY.md §10.9, which this row closed. A 403 from the " +
                    "ported leg means the published pattern was dropped or the guard stopped reading it.",
            )
            assertTrue(
                capture.reachedLeaf,
                "${case.label}: the ${leg.label} leg's request must reach the mounted handler; `+auth` " +
                    "refusing it would measure authentication instead of scope.",
            )
            when (case.expectedStatus) {
                NOT_FOUND -> assertTrue(
                    capture.declined && capture.text?.contains(ENDPOINT_MISSING_BODY) == true,
                    "${case.label}: the ${leg.label} leg's 404 must be the host's own, by declining, not one " +
                        "the leaf invented: ${render(capture.text)}.",
                )
                FORBIDDEN -> assertTrue(
                    capture.text?.contains(SCOPE_REFUSED_ERROR) == true,
                    "${case.label}: the ${leg.label} leg's 403 must be `ensure-scopes-checked`'s own body, so " +
                        "that a permission 403 cannot pass for a scope 403: ${render(capture.text)}.",
                )
                else -> fail("${case.label}: ${case.expectedStatus} is not a status this factory verifies.")
            }
            exact(capture)
        }
    }

    /**
     * One row of [aRestrictedTokenIsTreatedIdenticallyOnBothLegs].
     *
     * One status field, not two: the legs agree on every row, and a row that needed two would be a
     * divergence -- which is what this factory stopped recording when the guard gained the published
     * parameter patterns.
     */
    private class ScopeCase(
        val label: String,
        val method: String,
        val uri: String,
        /** True for a token whose scopes are restricted; false for the `::unrestricted` sentinel. */
        val restricted: Boolean,
        val expectedStatus: Long,
    )

    /**
     * An invalid `model` or `id` on `POST` and `DELETE`: **both** legs decline and the HOST answers.
     *
     * This case was the divergence the harness found on its first run, and it is now the assertion
     * that the divergence is closed. `defendpoint` does not leave the path parameters to Malli alone:
     * it INFERS a clout route regex from the same route-params schema
     * (`src/metabase/api/macros.clj:179-205` via `src/metabase/api/common/internal.clj:34-64`), so
     * `Models` becomes `card|dashboard|collection|document|exploration` and `ms/PositiveInt` becomes
     * its own `:api/regex`, `[1-9]\d*` (`src/metabase/util/malli/schema.clj:138-146`). A request
     * whose `model` or `id` does not match never matches the route at all --
     * `find-matching-handler` returns nothing and the handler calls `(respond nil)`
     * (`src/metabase/api/macros.clj:773-775`) -- so the host's `not-found-handler` answers, and the
     * Malli refusal at `src/metabase/bookmarks/api.clj:50-52` is unreachable through the router.
     *
     * `BookmarksModule`'s ownership test used to be coarser -- a `{placeholder}` matched any one
     * non-empty segment -- so it OWNED all of these, dispatched them into Spring and answered a 400
     * validation envelope. It now holds each parameter to the same pattern, published on the
     * operation that owns it (`BookmarksModule.OPERATIONS`), declines what the retained route
     * declines, and the host answers both legs from the same handler.
     * `backend/bookmarks/PARITY.md` §10.8 records the measurement, the fix and the two cases below
     * that are NOT declines.
     *
     * The list is the four originally measured paths plus three the same fix settles, each of which
     * was measured to diverge before it: a leading zero (`/card/007`, where `DELETE` answered **204**
     * against the retained 404 -- the widest gap of the set), an upper-case model (`/CARD/1`, since
     * neither regex carries a case-insensitive flag), and a percent-encoded digit (`/card/%31`, since
     * clout matches BEFORE `decode-route-params` percent-decodes,
     * `src/metabase/api/macros.clj:742`, so the retained route never sees a `1` there). The
     * over-long path is included as the control the segment-count rule already handled, so a
     * regression that broke counting rather than patterns would still be caught here.
     *
     * Both legs are compared field by field by [compare], so this is ordinary cross-leg parity and
     * not a pinned difference: status, the `declined` flag, the body kind, the parsed body and the
     * allow-listed headers all have to agree, and each leg is independently required to have DECLINED
     * -- which is what separates "the host answered its own 404" from "the module invented one".
     */
    @TestFactory
    @DisplayName("POST and DELETE with an invalid model or id: both legs decline and the host answers 404")
    fun invalidRouteParametersAreDeclinedByBothLegs(): List<DynamicNode> =
        listOf("post", "delete").flatMap { method ->
            listOf(
                "an unknown model" to "$URI_ROOT/bogus/1",
                "an upper-case model" to "$URI_ROOT/CARD/1",
                "a zero id" to "$URI_ROOT/card/0",
                "a negative id" to "$URI_ROOT/card/-1",
                "a leading-zero id" to "$URI_ROOT/card/007",
                "a non-numeric id" to "$URI_ROOT/card/abc",
                "a percent-encoded id" to "$URI_ROOT/card/%31",
                "an over-long path" to "$URI_ROOT/card/1/extra",
            ).map { (label, uri) ->
                DynamicTest.dynamicTest("${method.uppercase()} with $label") {
                    val normalized = Leg.entries.map { leg ->
                        withListFixture(emptyList()) {
                            val capture = dispatch(leg, request(method, uri, rastaToken))
                            assertTrue(
                                capture.reachedLeaf,
                                "${leg.label}: the request must reach the mounted handler to be declined by it.",
                            )
                            assertTrue(
                                capture.declined,
                                "${leg.label}: $label must be DECLINED -- the retained route regex refuses " +
                                    "the segment, so the leaf answers `(respond nil)` and the host's own 404 " +
                                    "follows. It answered ${render(capture.text)} instead. A ported 400 here " +
                                    "means the patterns `BookmarksModule.OPERATIONS` publishes no longer " +
                                    "match the inferred route regexes; PARITY.md §10.8 has the derivation.",
                            )
                            assertTrue(
                                capture.text?.contains(ENDPOINT_MISSING_BODY) == true,
                                "${leg.label}: the body must be the host's own, but was ${render(capture.text)}.",
                            )
                            exact(capture)
                        }
                    }
                    compare("${method.uppercase()} $uri ($label)", NOT_FOUND, normalized[0], normalized[1])
                }
            }
        }

    /**
     * The two boundary cases the route patterns ADMIT: an `{id}` no `Long` can hold, and one past the
     * item column's 32-bit range. Both legs route them, and both must answer identically.
     *
     * These are the other half of closing §10.8, and they are the reason the module's own
     * `{model}`/`{id}` validation is live production code rather than a mirror of something
     * unreachable. `[1-9]\d*` constrains the SHAPE of the segment and says nothing about its
     * magnitude, so:
     *
     *  - `99999999999999999999` matches the route on both legs. The retained decoder leaves a value
     *    it cannot parse as an integer untouched and `[:int {:min 1}]` then rejects it; the module's
     *    `validatedTargetOf` reproduces exactly that with `String.toLongOrNull`. Measured: both answer
     *    **400** with the same envelope, so the comparison below is an equality and not a pin.
     *  - `2147483648` is `Int.MAX_VALUE + 1`: a valid `[:int {:min 1}]` value that no row's item-id
     *    column can hold. `POST` is therefore a 404 -- `read-check` finds no such item -- and `DELETE`
     *    is the usual 204, since the retained delete never inspects how many rows it removed
     *    (`src/metabase/bookmarks/api.clj:64-74`).
     *
     * Asserted through [compare], so the 400's `errors` and `specific-errors` maps are compared as
     * parsed structures on both sides rather than merely counted -- and the per-leg status assertion
     * inside [compare] is what stops two legs that broke identically from passing.
     */
    @TestFactory
    @DisplayName("POST and DELETE with an id the route admits but no row can hold: identical on both legs")
    fun idsThatTheRoutePatternAdmitsAreAnsweredIdentically(): List<DynamicNode> =
        listOf(
            BoundaryIdCase("an id wider than Long, POST", "post", "99999999999999999999", BAD_REQUEST),
            BoundaryIdCase("an id wider than Long, DELETE", "delete", "99999999999999999999", BAD_REQUEST),
            BoundaryIdCase("an id past the 32-bit column, POST", "post", "2147483648", NOT_FOUND),
            BoundaryIdCase("an id past the 32-bit column, DELETE", "delete", "2147483648", NO_CONTENT),
        ).map { case ->
            DynamicTest.dynamicTest(case.label) {
                val normalized = Leg.entries.map { leg ->
                    withListFixture(emptyList()) {
                        val capture = dispatch(leg, request(case.method, "$URI_ROOT/card/${case.id}", rastaToken))
                        assertTrue(
                            !capture.declined,
                            "${leg.label}: `[1-9]\\d*` admits ${case.id}, so the route matches on both legs " +
                                "and the request must be ANSWERED rather than declined. A decline here means " +
                                "the pattern narrowed beyond the retained one.",
                        )
                        exact(capture)
                    }
                }
                compare(case.label, case.status, normalized[0], normalized[1])
            }
        }

    /** One row of [idsThatTheRoutePatternAdmitsAreAnsweredIdentically]. */
    private class BoundaryIdCase(
        val label: String,
        val method: String,
        val id: String,
        val status: Long,
    )

    @TestFactory
    @DisplayName("POST /api/bookmark/:model/:id answers 404 for an absent target, before any permission check")
    fun postAnswers404ForAnAbsentTarget(): List<DynamicNode> =
        TARGETS.map { kind ->
            DynamicTest.dynamicTest("absent $kind") {
                val normalized = Leg.entries.map { leg ->
                    withTargetFixture(kind, "target-absent") { targetId ->
                        val capture = dispatch(leg, request("post", targetUri(kind, targetId), rastaToken))
                        assertEquals(
                            NOT_FOUND_BODY,
                            capture.body,
                            "${leg.label}: `read-check` runs `check-404` before `check-403`.",
                        )
                        exact(capture)
                    }
                }
                compare("POST ${targetUri(kind, "<absent>")}", NOT_FOUND, normalized[0], normalized[1])
            }
        }

    @TestFactory
    @DisplayName("POST /api/bookmark/:model/:id answers 403 for a target that exists but is not readable")
    fun postAnswers403ForADeniedTarget(): List<DynamicNode> =
        TARGETS.map { kind ->
            DynamicTest.dynamicTest("denied $kind") {
                val normalized = Leg.entries.map { leg ->
                    withTargetFixture(kind, "present-no-permissions") { targetId ->
                        val capture = dispatch(leg, request("post", targetUri(kind, targetId), rastaToken))
                        assertEquals(
                            FORBIDDEN_BODY,
                            capture.body,
                            "${leg.label}: a present but unreadable target is the retained 403 message.",
                        )
                        exact(capture)
                    }
                }
                compare("POST ${targetUri(kind, "<denied>")}", FORBIDDEN, normalized[0], normalized[1])
            }
        }

    // ==============================================================================================
    // Region 12 -- DELETE /api/bookmark/:model/:id
    // ==============================================================================================

    @TestFactory
    @DisplayName("DELETE /api/bookmark/:model/:id removes the bookmark and answers 204, for all five targets")
    fun deleteRemovesTheBookmark(): List<DynamicNode> =
        TARGETS.map { kind ->
            DynamicTest.dynamicTest("DELETE $kind") {
                val specs = listOf(FixtureSpec(kind = kind, name = "delete me $kind", createdAtOffset = 10))
                val deletes = mutableListOf<Normalized>()
                val listings = mutableListOf<Normalized>()
                Leg.entries.forEach { leg ->
                    withListFixture(specs) { fixture ->
                        val itemId = fixture.items.single().itemId
                        val capture = dispatch(leg, request("delete", targetUri(kind, itemId), rastaToken))
                        assertEquals(
                            null,
                            capture.text,
                            "${leg.label}: a 204 carries no body at all.",
                        )
                        deletes += exact(capture)
                        val after = dispatch(leg, request("get", URI_ROOT, rastaToken))
                        assertEquals(
                            emptyList<Any?>(),
                            after.body,
                            "${leg.label}: the deleted bookmark must be gone from the list.",
                        )
                        listings += normalizeList(after, fixture)
                    }
                }
                compare("DELETE ${targetUri(kind, ":id")}", NO_CONTENT, deletes[0], deletes[1])
                compare("GET $URI_ROOT after DELETE $kind", OK, listings[0], listings[1])
            }
        }

    @TestFactory
    @DisplayName("DELETE /api/bookmark/:model/:id answers 204 for a bookmark that does not exist")
    fun deleteIsIdempotentForEveryTarget(): List<DynamicNode> =
        TARGETS.map { kind ->
            DynamicTest.dynamicTest("DELETE absent $kind") {
                val normalized = Leg.entries.map { leg ->
                    withTargetFixture(kind, "target-absent") { targetId ->
                        // No permission check on the delete path at all (AAP 0.9.3 C-7): the statement
                        // is scoped by `user_id` and matches nothing, so this is a 204 rather than a 404.
                        val capture = dispatch(leg, request("delete", targetUri(kind, targetId), rastaToken))
                        assertEquals(null, capture.text, "${leg.label}: a 204 carries no body at all.")
                        exact(capture)
                    }
                }
                compare("DELETE ${targetUri(kind, "<absent>")}", NO_CONTENT, normalized[0], normalized[1])
            }
        }

    // ==============================================================================================
    // Region 13 -- PUT /api/bookmark/ordering
    //
    // The reason this class exists. `wrap-json-body` is in both chains, so the body reaches the leaf
    // DECODED -- the shape that produced a 500 with a stack trace from the ported leg until it was
    // fixed, and the shape no other test in the tree can produce.
    // ==============================================================================================

    @Test
    @DisplayName("PUT /api/bookmark/ordering rewrites the whole ordering and answers 204")
    fun putOrderingRewritesTheWholeOrdering() {
        val specs = listOf(
            FixtureSpec(kind = "card", name = "ordering card", createdAtOffset = 10),
            FixtureSpec(kind = "dashboard", name = "ordering dashboard", createdAtOffset = 20),
            FixtureSpec(kind = "collection", name = "ordering collection", createdAtOffset = 30),
        )
        // With no ordering rows the list comes back by `created_at DESC`, which for these specs is spec
        // order. Both requested orderings must therefore DIFFER from it, or a leg that ignored the
        // `PUT` entirely would still satisfy the follow-up `GET` -- the case would pass while measuring
        // nothing. This guard is here because a trial perturbation of the requested order silently
        // landed on the natural order and the case still passed.
        val naturalOrder = specs.map { it.kind }
        val puts = mutableListOf<Normalized>()
        val listings = mutableListOf<Normalized>()
        val reorders = mutableListOf<Normalized>()
        val relistings = mutableListOf<Normalized>()
        Leg.entries.forEach { leg ->
            withListFixture(specs) { fixture ->
                val byKind = fixture.items.associateBy { it.kind }
                val firstOrder = listOf("dashboard", "card", "collection")
                assertTrue(
                    firstOrder != naturalOrder,
                    "The first requested ordering equals the natural `created_at DESC` order, so this " +
                        "case would pass even if the `PUT` were ignored. Choose a different order.",
                )
                val put = dispatchOrdering(leg, firstOrder, byKind)
                assertEquals(null, put.text, "${leg.label}: `PUT /ordering` answers 204 with no body.")
                puts += exact(put)
                val listed = dispatch(leg, request("get", URI_ROOT, rastaToken))
                assertEquals(
                    firstOrder,
                    (listed.body as List<*>).map { asJsonObject(it, "${leg.label} row")["type"] },
                    "${leg.label}: the list must come back in the ordering just written.",
                )
                listings += normalizeList(listed, fixture)

                // Written twice, because `save-ordering!` deletes every row for the user and inserts the
                // supplied list (`src/metabase/bookmarks/models/bookmark.clj:180-187`). A second write is
                // what exercises the delete half; a leg that only inserted would violate
                // `unique_bookmark_user_id_type_item_id` and fail here rather than at some later read.
                val secondOrder = listOf("card", "collection", "dashboard")
                assertTrue(
                    secondOrder != naturalOrder && secondOrder != firstOrder,
                    "The second requested ordering must differ from both the natural order and the " +
                        "first, or the re-order half of this case measures nothing.",
                )
                val reorder = dispatchOrdering(leg, secondOrder, byKind)
                reorders += exact(reorder)
                val relisted = dispatch(leg, request("get", URI_ROOT, rastaToken))
                assertEquals(
                    secondOrder,
                    (relisted.body as List<*>).map { asJsonObject(it, "${leg.label} row")["type"] },
                    "${leg.label}: the second ordering must replace the first.",
                )
                relistings += normalizeList(relisted, fixture)
            }
        }
        compare("PUT $URI_ORDERING", NO_CONTENT, puts[0], puts[1])
        compare("GET $URI_ROOT after PUT $URI_ORDERING", OK, listings[0], listings[1])
        compare("PUT $URI_ORDERING (re-order)", NO_CONTENT, reorders[0], reorders[1])
        compare("GET $URI_ROOT after re-order", OK, relistings[0], relistings[1])
    }

    private fun orderingBody(entries: List<Pair<String, Long>>): String =
        entries.joinToString(prefix = "{\"orderings\":[", postfix = "]}") { (type, itemId) ->
            "{\"type\":\"$type\",\"item_id\":$itemId}"
        }

    /**
     * The `PUT /ordering` bodies both implementations answer IDENTICALLY.
     *
     * Every row is a measured baseline from `backend/bookmarks/PARITY.md` 10.6, including the one that
     * section records as CLOSED: `item_id: 1.5` is rejected by both sides now that
     * `config/JacksonConfig.kt` disables float-to-int coercion. Asserting them here is what stops
     * either implementation drifting away from an agreement that was established by measurement rather
     * than by construction.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: the bodies PARITY 10.6 records as identical")
    fun putOrderingAgreesOnEveryMeasuredIdenticalCase(): List<DynamicNode> =
        listOf(
            Triple("an absent `orderings` key", "{}", BAD_REQUEST),
            Triple("an absent `item_id`", """{"orderings":[{"type":"card"}]}""", BAD_REQUEST),
            Triple("an absent `type`", """{"orderings":[{"item_id":1}]}""", BAD_REQUEST),
            Triple("a `type` outside the enum", """{"orderings":[{"type":"CARD","item_id":1}]}""", BAD_REQUEST),
            Triple("a fractional `item_id`", """{"orderings":[{"type":"card","item_id":1.5}]}""", BAD_REQUEST),
            Triple("a string `item_id`, coerced", """{"orderings":[{"type":"card","item_id":"12"}]}""", NO_CONTENT),
            Triple(
                "an undeclared key, dropped",
                """{"orderings":[{"type":"card","item_id":1,"junk":2}]}""",
                NO_CONTENT,
            ),
            Triple("an empty `orderings` array", """{"orderings":[]}""", NO_CONTENT),
        ).map { (label, body, expected) ->
            DynamicTest.dynamicTest(label) {
                val normalized = Leg.entries.map { leg ->
                    withListFixture(emptyList()) {
                        exact(dispatch(leg, request("put", URI_ORDERING, rastaToken, body)))
                    }
                }
                compare("PUT $URI_ORDERING ($label)", expected, normalized[0], normalized[1])
            }
        }

    /**
     * The four accepted deviations of `backend/bookmarks/PARITY.md` 10.3 to 10.5, asserted as the two
     * DIFFERENT bodies each side is recorded as producing.
     *
     * Skipping them would leave the harness silent about the one part of the wire format that is
     * knowingly not identical; asserting equality would fail. So each case pins BOTH sides to what
     * 10.3 to 10.5 record, which means a leg that changes -- in either direction, including one that
     * "fixes" the deviation without updating the document -- fails here with the document cited.
     * Status, envelope shape and the `errors` map are compared for equality as usual; only the one
     * recorded message differs.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: the deviations PARITY 10.3-10.5 record, on both sides")
    fun putOrderingDeviationsAreExactlyWhatParityRecords(): List<DynamicNode> =
        putOrderingDeviationCases.map { case ->
            DynamicTest.dynamicTest(case.label) {
                val captures = Leg.entries.associateWith { leg ->
                    withListFixture(emptyList()) { dispatch(leg, request("put", URI_ORDERING, rastaToken, case.body)) }
                }
                captures.forEach { (leg, capture) ->
                    assertEquals(
                        BAD_REQUEST,
                        capture.status,
                        "${case.label}: the ${leg.label} leg must still answer 400.",
                    )
                    val expected = if (leg == Leg.RETAINED) case.retainedMessage else case.portedMessage
                    assertEquals(
                        expected,
                        specificError(capture, case.path),
                        "${case.label}: the ${leg.label} leg's `specific-errors` message is not what " +
                            "backend/bookmarks/PARITY.md records. Either the implementation changed or the " +
                            "document is now wrong; both are findings.",
                    )
                }
                // Everything except the one recorded message is still held to equality: the envelope's
                // key set, its nesting, and the whole `errors` map.
                val retained = withoutSpecificErrors(captures.getValue(Leg.RETAINED))
                val ported = withoutSpecificErrors(captures.getValue(Leg.PORTED))
                compare("PUT $URI_ORDERING (${case.label}), envelope only", BAD_REQUEST, retained, ported)
            }
        }

    /**
     * Writes [order] as the caller's whole bookmark ordering on [leg], and returns the capture.
     *
     * The item ids come from the fixture the leg is running inside, which is why the mapping is a
     * parameter rather than a constant: each leg is built in its own fixture and the two disagree about
     * every generated id by construction (AAP 0.10.2's relational treatment).
     */
    private fun dispatchOrdering(leg: Leg, order: List<String>, byKind: Map<String, FixtureItem>): Capture =
        dispatch(
            leg,
            request("put", URI_ORDERING, rastaToken, orderingBody(order.map { it to byKind.getValue(it).itemId })),
        )

    /**
     * The seven `PUT /ordering` bodies whose refusal PARITY.md 10.3-10.5 records as differing, as data.
     *
     * Held apart from the factory above so the case list and the assertion change for different
     * reasons: a reader checking WHICH deviations are pinned reads only this, and a reader checking
     * HOW they are pinned reads only the factory. Each message below was measured on the leg it is
     * attributed to, not read off a schema.
     */
    private val putOrderingDeviationCases: List<DeviationCase> = listOf(
            DeviationCase(
                label = "an explicit null `orderings` (PARITY 10.3)",
                body = """{"orderings":null}""",
                path = listOf("orderings"),
                retainedMessage = "invalid type, received: nil",
                portedMessage = "missing required key, received: nil",
            ),
            DeviationCase(
                label = "an explicit null `item_id` (PARITY 10.3)",
                body = """{"orderings":[{"type":"card","item_id":null}]}""",
                path = listOf("orderings", "0", "item_id"),
                retainedMessage = "value must be an integer greater than zero., received: nil",
                portedMessage = "missing required key, received: nil",
            ),
            DeviationCase(
                label = "an explicit null `type` (PARITY 10.3)",
                body = """{"orderings":[{"type":null,"item_id":1}]}""",
                path = listOf("orderings", "0", "type"),
                retainedMessage = "should be either \"card\", \"dashboard\", \"collection\", \"document\" or " +
                    "\"exploration\", received: nil",
                portedMessage = "missing required key, received: nil",
            ),
            DeviationCase(
                label = "a numeric `type` (PARITY 10.4)",
                body = """{"orderings":[{"type":7,"item_id":1}]}""",
                path = listOf("orderings", "0", "type"),
                retainedMessage = "should be either \"card\", \"dashboard\", \"collection\", \"document\" or " +
                    "\"exploration\", received: 7",
                portedMessage = "should be either \"card\", \"dashboard\", \"collection\", \"document\" or " +
                    "\"exploration\", received: \"7\"",
            ),
            DeviationCase(
                label = "a boolean `type` (PARITY 10.4)",
                body = """{"orderings":[{"type":true,"item_id":1}]}""",
                path = listOf("orderings", "0", "type"),
                retainedMessage = "should be either \"card\", \"dashboard\", \"collection\", \"document\" or " +
                    "\"exploration\", received: true",
                portedMessage = "should be either \"card\", \"dashboard\", \"collection\", \"document\" or " +
                    "\"exploration\", received: \"true\"",
            ),
            DeviationCase(
                label = "a string where an array belongs (PARITY 10.5)",
                body = """{"orderings":"nope"}""",
                path = listOf("orderings"),
                retainedMessage = "invalid type, received: \"nope\"",
                portedMessage = "invalid type, received: nil",
            ),
            DeviationCase(
                label = "an `item_id` beyond Long (PARITY 10.5)",
                body = """{"orderings":[{"type":"card","item_id":99999999999999999999}]}""",
                path = listOf("orderings", "0", "item_id"),
                // PARITY.md §10.5 recorded `99999999999999999999N` for the retained side. The measured
                // value has no `N` suffix, so the document -- not the implementation -- was wrong;
                // §10.5 is corrected to the value asserted here.
                retainedMessage = "value must be an integer greater than zero., received: 99999999999999999999",
                portedMessage = "value must be an integer greater than zero., received: nil",
            ),
    )

    private class DeviationCase(
        val label: String,
        val body: String,
        /** Path into `specific-errors`; a numeric segment indexes an array. */
        val path: List<String>,
        val retainedMessage: String,
        val portedMessage: String,
    )

    /**
     * The single message at `path` inside a validation response's `specific-errors` map.
     *
     * The envelope nests a map per object level and an array per array level, and every leaf is a
     * one-element array of messages -- so the walk asserts that shape as it goes rather than assuming
     * it, and a shape change is reported here instead of surfacing as a null comparison.
     */
    private fun specificError(capture: Capture, path: List<String>): String {
        val body = asJsonObject(capture.body, "${capture.leg.label} validation body")
        var cursor: Any? = body["specific-errors"]
            ?: fail("${capture.leg.label}: the validation body has no `specific-errors` map: ${render(body)}")
        path.forEach { segment ->
            cursor = when (val current = cursor) {
                is Map<*, *> -> current[segment]
                is List<*> -> current.getOrNull(
                    segment.toIntOrNull()
                        ?: fail("Path segment '$segment' indexes an array but is not a number."),
                )
                else -> fail(
                    "${capture.leg.label}: `specific-errors` ended at ${render(current)} before path " +
                        "segment '$segment'.",
                )
            }
        }
        val messages = cursor as? List<*>
            ?: fail(
                "${capture.leg.label}: `specific-errors` at ${path.joinToString(".")} is ${render(cursor)} " +
                    "rather than an array of messages.",
            )
        assertEquals(
            1,
            messages.size,
            "${capture.leg.label}: `specific-errors` at ${path.joinToString(".")} carries ${messages.size} messages.",
        )
        return messages.single() as? String
            ?: fail("${capture.leg.label}: the message at ${path.joinToString(".")} is ${render(messages.single())}.")
    }

    /** The validation response with `specific-errors` removed, so the rest can be compared exactly. */
    private fun withoutSpecificErrors(capture: Capture): Normalized {
        val body = asJsonObject(capture.body, "${capture.leg.label} validation body")
        return Normalized(
            leg = capture.leg,
            declined = capture.declined,
            reachedLeaf = capture.reachedLeaf,
            status = capture.status,
            headers = allowListedHeaders(capture),
            bodyKind = capture.bodyKind,
            body = body.filterKeys { it != "specific-errors" },
            createdAt = null,
        )
    }

    // ==============================================================================================
    // Region 14 -- the unauthenticated contract
    // ==============================================================================================

    @TestFactory
    @DisplayName("Every operation answers 401 for a caller with no session, identically")
    fun unauthenticatedCallersGetTheRetained401(): List<DynamicNode> =
        listOf(
            Triple("GET", "get", URI_ROOT),
            Triple("POST", "post", "$URI_ROOT/card/1"),
            Triple("DELETE", "delete", "$URI_ROOT/card/1"),
            Triple("PUT", "put", URI_ORDERING),
        ).map { (label, method, uri) ->
            DynamicTest.dynamicTest("$label without a session") {
                val json = if (method == "put") """{"orderings":[]}""" else null
                val normalized = Leg.entries.map { leg ->
                    val capture = dispatch(leg, request(method, uri, session = null, json = json))
                    assertEquals(
                        UNAUTHENTICATED_BODY,
                        capture.body,
                        "${leg.label}: `+auth` answers with the retained plain-text body.",
                    )
                    assertTrue(
                        !capture.reachedLeaf,
                        "${leg.label}: `+auth` must refuse BEFORE the mounted handler is reached.",
                    )
                    exact(capture)
                }
                compare("$label $uri (no session)", UNAUTHORIZED, normalized[0], normalized[1])
            }
        }

    // ==============================================================================================
    // Region 15 -- fall-through: the module declines and the HOST answers
    // ==============================================================================================

    /**
     * Unmatched paths, unmatched methods, and the three methods a Spring `DispatcherServlet` is most
     * likely to answer on its own.
     *
     * Both legs must DECLINE -- `(respond nil)` from the retained namespace handler
     * (`src/metabase/api/macros.clj:773-775`), and no response at all from `BookmarksModule.handle`,
     * which matches the request against its four published operations first -- so the host's own
     * `not-found-handler` produces the localized 404 (`src/metabase/api_routes/routes.clj:151-156`).
     *
     * This is the regression guard for three specific inventions: a Kotlin-produced 404 (which would
     * show as `declined = false` even though the status matched), a 405 (which the retained
     * implementation has nowhere), and a `TRACE` that echoes the request -- and the request here
     * carries a session header, which is exactly what a TRACE echo would disclose.
     *
     * `OPTIONS` is included with its own expectation: the host answers it at
     * `src/metabase/server/routes.clj:121`, ABOVE the `/api` context, so neither leg is reached at
     * all. That is asserted rather than glossed, because "neither leg was reached" and "both legs
     * declined" are different facts and only one of them is true here.
     */
    @TestFactory
    @DisplayName("Unmatched paths and methods fall through to the host's 404, on both legs")
    fun unmatchedRequestsFallThroughToTheHost(): List<DynamicNode> =
        listOf(
            FallThroughCase("an unknown sub-path", "get", "$URI_ROOT/nope", NOT_FOUND, declines = true),
            FallThroughCase("an over-long path", "get", "$URI_ROOT/card/1/extra", NOT_FOUND, declines = true),
            FallThroughCase("PATCH on the collection", "patch", URI_ROOT, NOT_FOUND, declines = true),
            FallThroughCase("GET on /ordering", "get", URI_ORDERING, NOT_FOUND, declines = true),
            FallThroughCase("PUT on a target", "put", "$URI_ROOT/card/1", NOT_FOUND, declines = true),
            // HEAD carries no entity: the host's stack strips it, identically on both legs, so the
            // body text is not asserted here -- the cross-leg body comparison still is, and it is what
            // would catch one leg starting to send one.
            FallThroughCase("HEAD on the collection", "head", URI_ROOT, NOT_FOUND, declines = true, hostBody = false),
            FallThroughCase("TRACE on the collection", "trace", URI_ROOT, NOT_FOUND, declines = true),
            FallThroughCase("OPTIONS on the collection", "options", URI_ROOT, OK, declines = false, hostBody = false),
        ).map { case ->
            DynamicTest.dynamicTest(case.label) {
                val normalized = Leg.entries.map { leg ->
                    val capture = dispatch(leg, request(case.method, case.uri, rastaToken))
                    if (case.declines) {
                        assertTrue(
                            capture.reachedLeaf,
                            "${leg.label}: the request must reach the mounted handler to be declined by it.",
                        )
                        assertTrue(
                            capture.declined,
                            "${leg.label}: the mounted handler must DECLINE (respond nil), leaving the 404 to " +
                                "the host. It answered ${render(capture.body)} instead.",
                        )
                        // `contains` rather than equality, because `not-found-handler`'s body is a
                        // DEFERRED i18n value (`src/metabase/api_routes/routes.clj:150-156`) and how
                        // it renders is the host's business, not this port's: a record is `coll?`, so
                        // `wrap-streamed-json-response` JSON-encodes it. What matters here is that
                        // the text is the HOST's message rather than one the module invented, and
                        // that both legs carry the identical structure -- which the cross-leg body
                        // comparison asserts a few lines further down.
                        if (case.hostBody) {
                            assertTrue(
                                capture.text?.contains(ENDPOINT_MISSING_BODY) == true,
                                "${leg.label}: the 404 body is ${render(capture.text)}, which is not the " +
                                    "host's own \"$ENDPOINT_MISSING_BODY\".",
                            )
                        }
                    } else {
                        assertTrue(
                            !capture.reachedLeaf,
                            "${leg.label}: the host answers this above the route map, so no leg may see it.",
                        )
                    }
                    assertTrue(
                        capture.text?.contains(SESSION_HEADER, ignoreCase = true) != true,
                        "${leg.label}: the response body echoes the session header, which is a disclosure.",
                    )
                    exact(capture)
                }
                compare(
                    "${case.method.uppercase()} ${case.uri} (${case.label})",
                    case.status,
                    normalized[0],
                    normalized[1],
                )
            }
        }

    private class FallThroughCase(
        val label: String,
        val method: String,
        val uri: String,
        val status: Long,
        val declines: Boolean,
        /** False where the host answers without an entity, i.e. `HEAD` and the CORS pre-flight. */
        val hostBody: Boolean = true,
    )
}
