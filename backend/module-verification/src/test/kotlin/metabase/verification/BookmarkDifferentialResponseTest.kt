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
 * exactly as `src/metabase/api_routes/routes.clj:186-190` wraps it, so the
 * unauthenticated contract is a pass-through on both sides rather than a
 * reimplementation.
 *
 * Between `+auth` and the leaf sits `RingEntryPoint.errorBoundary(leaf, "/bookmark",
 * implementation)`, in the exact position the route map puts it on BOTH arms of the
 * rollback switch (`:186-190`). It is here for the same reason `+auth` is: a stack
 * without it is not the stack a client reaches, and the whole 500 contract -- the
 * sanitized body of QA P6-1 and the protected ERROR record of QA P7-1 -- lives in it.
 * Region 16 is what measures that contract; Regions 10 to 15 measure that it is
 * TRANSPARENT to every response the four endpoints actually contract for, which is a
 * claim about the boundary as much as about the port.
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
 *    integer and replaced by a position-derived token; a sanitized failure's `error_id`
 *    is asserted to be a parseable UUID and to be the identifier the protected log
 *    record carries, then replaced by a token, because it is fresh per failure by
 *    design; `created_at` is first compared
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
 * own fixture ids; and the callback wrappers box their result so a fixture that never
 * ran its body is a failure rather than a silent pass.
 *
 * NO CASE IS EXEMPT FROM THE EQUALITY GATE
 * ==================================================================================
 * There is no per-leg expected value anywhere in this class. A factory that pinned
 * seven `PUT /ordering` validation bodies to one value for the retained leg and another
 * for the ported one was removed at this checkpoint, together with its case data, and
 * those seven now sit in `putOrderingAgreesOnEveryMeasuredIdenticalCase` under the same
 * `compare(...)` as every other row -- the divergences themselves having been closed at
 * their root cause in `web/BookmarkExceptionHandler`. AAP 0.10.2 compares `message`,
 * `errors` and `specific-errors` by equality and AAP 0.2.4 freezes the wire format, so a
 * pinned divergence was a green gate over a known mismatch. If a comparison here fails,
 * the retained leg is the authority and the Kotlin side is what changes.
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
import java.util.zip.GZIPInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

        /**
         * The `Accept` header name, lower-cased as Ring delivers it.
         *
         * It names a REQUEST header the scenarios below set, and simultaneously a RESPONSE header
         * neither leg may emit: Spring's 406 and 415 paths put the supported types into one, and the
         * retained stack sets it nowhere, so [allowListedHeaders] admits it precisely so its
         * appearance on one leg is a comparison failure rather than an invisible extra.
         */
        const val ACCEPT_HEADER = "accept"

        /**
         * The four `Accept` values every operation must answer identically, on both legs.
         *
         * A concrete type no Jackson converter writes, a concrete type nothing in this context
         * writes, the wildcard, and the type the module actually emits. The first two are the values
         * that produced a Kotlin 406 before `config/WebConfig.configureContentNegotiation` existed
         * (QA F4-1); the last two are the controls that show negotiation was fixed rather than
         * broken for everyone.
         */
        val ACCEPT_VALUES = listOf("text/plain", "application/xml", "*/*", "application/json")

        /**
         * Request content types the retained parse rule REFUSES, and the absent case beside them.
         *
         * `parse-json-or-exc` parses `:body` only when the raw header matches
         * `^application/(.+?\+)?json` (`src/metabase/server/middleware/json.clj:93-103`); the regex
         * carries no case-insensitive flag and is anchored only at the start. `null` here means the
         * header is omitted entirely, which fails the match for the simplest possible reason: there
         * is nothing to match against.
         */
        val NON_JSON_CONTENT_TYPES = listOf("text/plain", "text/plain;charset=UTF-8", "application/xml", null)

        /**
         * Request content types the retained parse rule ADMITS, so the body is still decoded.
         *
         * The `(.+?\+)?` group is what makes a vendor `+json` type parse, and the prefix anchoring is
         * what makes a trailing `;charset=` parameter irrelevant.
         */
        val JSON_CONTENT_TYPES = listOf(
            "application/json",
            "application/json;charset=UTF-8",
            "application/vnd.api+json",
        )

        /**
         * Transport-compression negotiation, which the composed stack performs for both legs.
         *
         * `wrap-gzip` is mounted in the host's middleware onion (`src/metabase/server/handler.clj:110`)
         * and `composeStack` builds each leg through `make-handler`, which applies that whole onion
         * (`:121-127,143-148`) -- so the compression decision below is the production one for both
         * legs, not something this harness simulates.
         */
        const val ACCEPT_ENCODING_HEADER = "accept-encoding"
        const val CONTENT_ENCODING_HEADER = "content-encoding"
        const val GZIP_ENCODING = "gzip"

        /** GZIP's two magic bytes, so a "compressed" body can be verified rather than assumed. */
        const val GZIP_MAGIC_FIRST = 0x1f
        const val GZIP_MAGIC_SECOND = 0x8b

        /**
         * The security header Region 18 is about, and the one header [allowListedHeaders] cannot admit.
         *
         * `add-security-headers` sets it on every response, and its value carries a `'nonce-...'`
         * token generated FRESH per request (`src/metabase/server/middleware/security.clj:27-33,594`),
         * so an ordinary cross-leg equality on it would compare two random strings. That is why QA
         * P6-1 -- a module-reported 4xx keeping a nonce the retained leg's 4xx does not have -- was
         * invisible to every other scenario in this file, and why Region 18 compares it explicitly
         * with the nonce masked instead of admitting it to the allow-list.
         */
        const val SECURITY_POLICY_HEADER = "content-security-policy"

        /**
         * The nonce token inside that header, and the placeholder it is replaced with.
         *
         * `(format "'nonce-%s'" nonce)` is how the policy embeds it
         * (`src/metabase/server/middleware/security.clj:249-250,279-280`), so the pattern matches the
         * whole quoted token: whether one is present is what Region 18 asserts, and masking the value
         * is what lets the rest of the policy be compared for equality.
         */
        val SECURITY_POLICY_NONCE = Regex("'nonce-[^']*'")
        const val SECURITY_POLICY_NONCE_TOKEN = "'nonce-<masked>'"

        /**
         * The gzip scenario's fixture: twelve rows, each carrying [COMPRESSIBLE_DESCRIPTION].
         *
         * Twelve rather than the thousand the performance measurement used, because the assertion here
         * is agreement on the negotiated encoding and not a throughput number: `wrap-gzip` applies no
         * size threshold to an `InputStream` body, so the compression decision is identical at twelve
         * rows and at a thousand, and twelve `with-temp` cards cost this suite a fraction of what a
         * thousand would.
         */
        const val COMPRESSIBLE_ROW_COUNT = 12

        /**
         * Long, highly repetitive text, so the compressed payload is unambiguously smaller than the
         * JSON. `description` is a projection every target kind carries
         * (`src/metabase/bookmarks/models/bookmark.clj:131-151`), so it reaches the response body
         * verbatim.
         */
        const val COMPRESSIBLE_DESCRIPTION =
            "compressible bookmark description compressible bookmark description " +
                "compressible bookmark description compressible bookmark description " +
                "compressible bookmark description compressible bookmark description"

        /**
         * The compression ratio below which the gzip scenario refuses to call a response compressed.
         *
         * Deliberately far below what GZIP achieves on this fixture -- the text above repeats every few
         * words -- so the assertion fails on "not compressed at all" rather than on a change in GZIP's
         * output between JDK versions.
         */
        const val GZIP_MIN_RATIO = 2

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

        /**
         * The `specific-errors` message for an `orderings` key the schema never saw.
         *
         * `mu/humanize-include-value` renders `missing required key` and appends the `pr-str` of the
         * value, which for an absent key is `nil` (`src/metabase/util/malli.cljc:23-27`). It is the
         * retained answer both for a literal `{}` and for every media type
         * [refusedMediaTypeCases] lists, which is the whole point of those rows.
         */
        const val MISSING_ORDERINGS_MESSAGE = "missing required key, received: nil"

        // Four constants stood here until 2026-08-28: the two top-level keys of a validation body,
        // the member key inside them, and the `describe` string that key carries. They existed for
        // `putOrderingTopLevelStringBodyIsPinnedOnBothSides`, which read each leg's whole
        // `specific-errors` and `errors` value by name because the two legs disagreed about the SHAPE
        // of both -- the seam divergence of PARITY.md 10.16, closed in
        // `metabase.compat.RingTypes.requestBody`. That factory's four bodies are now equality rows of
        // `putOrderingAgreesOnEveryMeasuredIdenticalCase`, where `exact` and `compare` hold the whole
        // envelope on both legs, so no key and no describe string is pinned to a literal anywhere here.
        // `specificError`'s own walk uses the literals it always did, so nothing that passed before
        // depended on the four.

        /**
         * A syntactically valid ordering body, used where the body must be well formed and must NOT
         * be decoded. The item id is irrelevant by construction: every request carrying this body is
         * one whose media type means the body is never read.
         */
        const val VALID_ORDERING_BODY = """{"orderings":[{"type":"card","item_id":1}]}"""

        /**
         * The form-encoded media type, which is the one refused type with a SECOND retained path:
         * `wrap-params` parses it into `:form-params` before the JSON middleware runs. See
         * [putOrderingDeviationCases] for what that produces and why it is recorded rather than
         * reproduced.
         */
        const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded"

        /**
         * An item id no fixture creates, for the delete that must match nothing.
         *
         * Safe to hard-code because the delete performs no existence or permission check at all
         * (`src/metabase/bookmarks/api.clj:64-74`, AAP 0.9.3 C-7): the statement is scoped by
         * `user_id` and `item_id`, so an id belonging to nothing is exactly the input under test, and
         * the case that uses it runs in an EMPTY fixture.
         */
        const val ABSENT_ITEM_ID = 999_999L

        /**
         * The maximum JSON nesting depth the HOST accepts, which is the ceiling the module matches.
         *
         * Jackson 2.21.5's `StreamReadConstraints` default, reached through Cheshire in
         * `mw.json/wrap-json-body` (`src/metabase/server/middleware/json.clj:93-103`). QA P5-2: the
         * module carries Jackson 3.1.4, whose default is 500, so a body between the two was accepted
         * by the host and then refused by the module; `config/JacksonConfig.kt` raises the module's
         * limit to this number. Depths BELOW it are rows of [putOrderingAgreesAtEveryNestingDepth];
         * a body nested this deep exceeds it -- the outer object counts as one level -- and is the
         * subject of [hostRefusesADeeperBodyThanItsOwnLimitBeforeEitherLegIsEntered].
         */
        const val HOST_MAX_NESTING_DEPTH = 1000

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

        // ------------------------------------------------------------------------------------------
        // Region 17 -- the route error boundary (QA P6-1 and P7-1).
        // ------------------------------------------------------------------------------------------

        /** `app-db` -- the application database, as the `DataSource` the DDL below executes against. */
        const val APP_DB_NS = "metabase.app-db.core"
        const val APP_DB_VAR = "app-db"

        /** `execute!` -- how every retained test issues raw DDL (`test/metabase/testing_api/api_test.clj:91-94`). */
        const val NEXT_JDBC_NS = "next.jdbc"
        const val EXECUTE_VAR = "execute!"

        const val EX_INFO_VAR = "ex-info"
        const val VECTOR_VAR = "vector"
        const val PR_STR_VAR = "pr-str"
        const val THROWABLE_TO_MAP_VAR = "Throwable->map"
        const val EX_DATA_VAR = "ex-data"

        /**
         * The host's logging surface, reached through the host's own vars.
         *
         * `for-ns` installs a real Log4j 2 appender on a `LoggerConfig` named for one logger and hands
         * back an `AutoCloseable` that removes it again (`src/metabase/logger/core.clj:148-170`), which
         * is how these assertions read what the boundary emitted.
         *
         * `metabase.logger.core/messages` -- the 250-entry ring buffer `/api/logger/logs` serves -- was
         * tried first and is NOT usable here, which is worth recording because it is the obvious
         * choice. Measured in this JVM, mid-class: the `metabase` `LoggerConfig` reports
         * `getAppenders={}` and the buffer's newest 250 entries come from three unrelated loggers, so
         * something in the run reconfigures Log4j 2 after `metabase.logger.core` has attached its
         * appender -- and `has-added-appender?` is a `defonce` atom, so it is never re-attached. A
         * control emission through `clojure.tools.logging/log*` therefore arrives nowhere, and every
         * assertion built on the buffer fails while the boundary logs perfectly. `for-ns` creates its
         * own `LoggerConfig` at the exact logger name, so it is immune to the state of any ancestor.
         *
         * `clojure.tools.logging` and `clojure.tools.logging.impl` remain for the failure diagnostic
         * only: naming the selected factory is what distinguishes "the boundary did not log" from
         * "logging is not wired the way this test assumes".
         */
        const val LOGGER_CORE_NS = "metabase.logger.core"
        const val FOR_NS_VAR = "for-ns"
        const val EFFECTIVE_NS_LOGGER_VAR = "effective-ns-logger"
        const val TOOLS_LOGGING_NS = "clojure.tools.logging"
        const val TOOLS_LOGGING_IMPL_NS = "clojure.tools.logging.impl"
        const val LOGGER_FACTORY_VAR = "*logger-factory*"

        /** The logger name `backend/README.md` tells an operator to grep for. */
        const val ERROR_BOUNDARY_LOGGER = "metabase.compat.error-boundary"

        /**
         * The two renderings of a throwable a layout can produce, either of which proves one arrived.
         *
         * `for-ns` borrows whichever layout the nearest ancestor appender carries
         * (`src/metabase/logger/core.clj:108-113`), and `test_config/log4j2-test.xml` attaches a
         * `PatternLayout` and a `JsonLayout` to the root, so the assertion must accept both: a pattern
         * layout writes the stack as `\n\tat ...` and a JSON layout as a `thrown` member. Naming both
         * is what keeps the assertion about the throwable rather than about the configuration.
         */
        val STACK_TRACE_MARKERS = listOf("\tat ", "thrown")

        const val SERVER_ERROR = 500L

        /**
         * The status the returned-5xx scenario uses, and the status it must keep.
         *
         * The boundary replaces a 5xx entity but preserves the status the implementation chose, for the
         * same reason it preserves a 4xx one: the status is a statement about the request that the
         * caller is entitled to, and only the ENTITY was disclosing.
         */
        const val SERVICE_UNAVAILABLE = 503L

        /**
         * The two failure stages a record can name.
         *
         * `module-dispatch` is a raise or a synchronous throw -- there is a throwable, and it is
         * attached to the record. `module-response` is a 5xx the implementation RETURNED, where there
         * is no throwable at all, and a record that claimed one would be inventing it.
         */
        const val MODULE_DISPATCH_STAGE = "module-dispatch"
        const val MODULE_RESPONSE_STAGE = "module-response"

        /**
         * The client-visible text of a sanitized failure, identical to the retained `hide-stacktraces`
         * branch (`src/metabase/server/middleware/exceptions.clj:46-49`).
         *
         * Written as a literal rather than read from the implementation, so a change on either side
         * fails here instead of agreeing quietly.
         */
        const val SANITIZED_MESSAGE_TEXT = "Something went wrong"
        const val MESSAGE_KEY = "message"
        const val ERROR_ID_KEY = "error_id"

        /**
         * What the two legs' `error_id` values are replaced by before the structural comparison.
         *
         * Canonicalized for the same reason the `POST` row's surrogate id is: it is a fresh UUID per
         * failure, so cross-leg equality is not merely absent but meaningless. It is asserted to be a
         * parseable UUID, and asserted to be the SAME identifier the protected record carries, before
         * being replaced -- so nothing about it is discarded unchecked.
         */
        const val ERROR_ID_TOKEN = "<error-id>"

        /**
         * The bookmark table both list queries read, and the name it is parked under while a scenario
         * needs both of them to fail against the real application database.
         *
         * `card_bookmark` is one of the five branches of the `UNION ALL`
         * (`src/metabase/bookmarks/models/bookmark.clj:72-125`) and of its Exposed counterpart, so
         * renaming it away breaks `GET /api/bookmark` on BOTH legs -- which is the closest reachable
         * analogue of the QA reproduction, where the table was present but unreadable.
         *
         * `ALTER TABLE ... RENAME TO ...` is accepted by all three supported application databases, so
         * the scenario is engine-neutral like the rest of this file.
         */
        const val FAILING_TABLE = "card_bookmark"
        const val PARKED_TABLE = "card_bookmark_error_boundary_parked"

        /** The measured shape of the P6-1 leak, reproduced as an injected failure. */
        const val LEAKY_MESSAGE = "ERROR: permission denied for table card_bookmark"
        const val LEAKY_SQL =
            "SELECT card_bookmark.id, card_bookmark.card_id FROM card_bookmark WHERE card_bookmark.user_id = ?"
        const val LEAKY_UNCOMPILED = "{:select [:card_bookmark.id], :from [:card_bookmark]}"
        const val LEAKY_BOUND_ARGUMENT = 1L
        const val LEAKY_BOUND_ARGUMENT_COUNT = 6

        /**
         * Everything the two measured 500 bodies disclosed, and nothing a sanitized body legitimately
         * contains.
         *
         * The `Throwable->map` keys (`trace`, `via`, `cause`), Toucan's ex-data (`sql`, `args`,
         * `uncompiled`), the `SQLException` defmethod's addition (`sql-exception-chain`), the table the
         * query touched, the refusal text, the exception class names, the package prefixes that name
         * either implementation, and a Kotlin or Clojure source-file fragment from any stack frame.
         * Compared case-insensitively against the bytes the client would read.
         */
        val FORBIDDEN_DISCLOSURES = listOf(
            "trace",
            "via",
            "cause",
            "sql",
            "args",
            "uncompiled",
            "sql-exception-chain",
            "card_bookmark",
            "permission denied",
            "not found",
            "ExceptionInfo",
            "SQLException",
            "RuntimeException",
            "metabase.bookmarks.",
            "org.jetbrains.exposed.",
            "jakarta.servlet.",
            "toucan2.",
            ".kt:",
            ".clj:",
        )

        /**
         * A generous ceiling on the sanitized entity.
         *
         * The QA baselines were 19,499 bytes on the ported leg and 72,021 on the retained one; the
         * replacement is a fixed two-key object. This asserts the order of magnitude rather than a byte
         * count that would move with the identifier's rendering.
         */
        const val MAX_SANITIZED_BODY_LENGTH = 200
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

    // Region 17's handles: raw DDL against the application database, the two throwable constructors
    // whose leak shape the sanitized body has to hide, and the host's logging surface.
    private val appDbFn: IFn by lazy { ClojureRuntime.fn(APP_DB_NS, APP_DB_VAR) }
    private val executeFn: IFn by lazy { ClojureRuntime.fn(NEXT_JDBC_NS, EXECUTE_VAR) }
    private val exInfoFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, EX_INFO_VAR) }
    private val vectorFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, VECTOR_VAR) }
    private val prStrFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, PR_STR_VAR) }
    private val throwableToMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, THROWABLE_TO_MAP_VAR) }
    private val exDataFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, EX_DATA_VAR) }
    private val forNsFn: IFn by lazy { ClojureRuntime.fn(LOGGER_CORE_NS, FOR_NS_VAR) }
    private val effectiveNsLoggerFn: IFn by lazy { ClojureRuntime.fn(LOGGER_CORE_NS, EFFECTIVE_NS_LOGGER_VAR) }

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

    /**
     * `:item_id`, for reading back the value an accepted `PUT /ordering` actually STORED.
     *
     * `bookmark_ordering.item_id` is the one column whose value a response cannot show: a 204 carries
     * no body, so [putOrderingAgreesOnEveryAcceptedItemIdForm] would be satisfied by a leg that
     * decoded `1e3` to something other than `1000`.
     */
    private val itemIdKey: Any by lazy { ClojureRuntime.keyword(null, "item_id") }
    private val tokenScopesKey: Any by lazy { ClojureRuntime.keyword(null, TOKEN_SCOPES_KEY_NAME) }

    // Region 17's keywords: the next.jdbc connectable key, and the three Toucan ex-data keys whose
    // disclosure P6-1 measured.
    private val datasourceKey: Any by lazy { ClojureRuntime.keyword(null, "datasource") }
    private val sqlKey: Any by lazy { ClojureRuntime.keyword(null, "sql") }
    private val argsKey: Any by lazy { ClojureRuntime.keyword(null, "args") }
    private val uncompiledKey: Any by lazy { ClojureRuntime.keyword(null, "uncompiled") }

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

    /**
     * Which implementation a dispatch went through. Only the mounted leaf differs.
     *
     * [label] names the leg in a failure message. [implementation] is the label
     * `src/metabase/api_routes/routes.clj:186-190` hands to `RingEntryPoint.errorBoundary` for that
     * arm, and is what the boundary's protected ERROR record carries. The two are deliberately
     * different strings: this file's vocabulary is retained/ported and production's is
     * clojure/kotlin, so asserting a record against the PRODUCTION label is what proves the harness
     * mounted the boundary the way the router mounts it rather than with a label of its own.
     */
    private enum class Leg(val label: String, val implementation: String) {
        RETAINED("retained", "clojure"),
        PORTED("ported", "kotlin"),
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
     * the namespace handler (`src/metabase/api_routes/routes.clj:158-160,186-190`). Outside it, an
     * unauthenticated request would look like a leaf that answered 401; inside it, `+auth`'s refusal
     * is visibly a refusal that never reached either implementation -- which is the fact the
     * unauthenticated scenarios assert.
     *
     * `RingEntryPoint.errorBoundary` sits between `+auth` and the probe, because that is exactly
     * where `src/metabase/api_routes/routes.clj:186-190` puts it on BOTH arms of the rollback
     * switch: `(+auth (RingEntryPoint/errorBoundary <leaf> "/bookmark" <implementation>))`. Two
     * consequences are deliberate. First, a stack composed without it would no longer be production's
     * stack, so every scenario in this file would be comparing a shape no client can reach -- and the
     * 500 cases in Region 16 could not exist at all. Second, the probe stays INSIDE the boundary
     * rather than outside it: `declined` and `reachedLeaf` are statements about what the
     * IMPLEMENTATION did, and a probe outside the boundary would record the boundary's sanitized
     * answer instead, silently changing what every fall-through case asserts.
     */
    private fun composeStack(leaf: IFn, leg: Leg): IFn {
        val bounded = RingEntryPoint.errorBoundary(Probe(leaf), PREFIX, leg.implementation)
        val mounted = plusAuthFn.invoke(bounded) as? IFn
            ?: fail("`$ROUTES_COMMON_NS/$PLUS_AUTH_VAR` did not return a Ring handler.")
        val routeMap = hashMapFn.invoke(PREFIX, mounted)
        val apiRoutes = routesFn.invoke(routeMapHandlerFn.invoke(routeMap), notFoundHandler)
        return makeHandlerFn.invoke(makeRoutesFn.invoke(apiRoutes)) as? IFn
            ?: fail("`$SERVER_CORE_NS/$MAKE_HANDLER_VAR` did not return a Ring handler.")
    }

    private val retainedStack: IFn by lazy { composeStack(retainedLeaf(), Leg.RETAINED) }
    private val portedStack: IFn by lazy { composeStack(portedLeaf(), Leg.PORTED) }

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
     * @param accept the `Accept` REQUEST header, or `null` to send none. Distinct from the `:accept`
     *   Ring key above, which `build-mock-request` sets and which only
     *   `test/metabase/test/http_client.clj` itself reads: a mounted handler sees the HTTP header and
     *   nothing else, so a scenario about `Accept` has to set this one. The retained stack never
     *   consults it (`src/metabase/server/middleware/json.clj:56-68`), which is the property the
     *   [theAcceptHeaderIsIgnoredByEveryOperation] cases measure.
     * @param contentType the `Content-Type` REQUEST header, or `null` to send none. Defaults to JSON
     *   because that is what `build-mock-request` sends unconditionally, even bodiless. It is set
     *   explicitly by the cases that exercise the retained parse rule at
     *   `src/metabase/server/middleware/json.clj:93-103`.
     * @param acceptEncoding the `Accept-Encoding` a client advertises, or `null` to advertise none --
     *   in which case the header is OMITTED, which is what every other scenario here wants.
     *   `wrap-gzip` reads it as `(get-in req [:headers "accept-encoding"] "")`
     *   (`ring.middleware.gzip/gzip-response`), so a lower-cased name is required and an absent key is
     *   read as the empty string. Only [gzipNegotiationAgreesOnBothLegs] passes a value.
     */
    private fun request(
        method: String,
        uri: String,
        session: String?,
        json: String? = null,
        accept: String? = null,
        contentType: String? = JSON_CONTENT_TYPE,
        acceptEncoding: String? = null,
    ): Any {
        val headerPairs = mutableListOf<Any?>()
        if (contentType != null) {
            headerPairs += CONTENT_TYPE_HEADER
            headerPairs += contentType
        }
        if (accept != null) {
            headerPairs += ACCEPT_HEADER
            headerPairs += accept
        }
        if (session != null) {
            headerPairs += SESSION_HEADER
            headerPairs += session
        }
        if (acceptEncoding != null) {
            headerPairs += ACCEPT_ENCODING_HEADER
            headerPairs += acceptEncoding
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
        /**
         * The throwable the mounted implementation produced, when it produced one.
         *
         * Recorded by the probe -- which sits INSIDE the error boundary -- so it is the failure as the
         * implementation raised it, before anything sanitized it. Region 17 is what needs it: a
         * sanitized body proves nothing on its own, because a failure that disclosed nothing in the
         * first place would produce the same body. Comparing this against the response is what makes
         * "the disclosure existed and was withheld" an assertion rather than an assumption.
         */
        val innerFailure: Throwable?,

        /**
         * The number of bytes that went ON THE WIRE, before any content decoding -- so a compressed
         * response reports its compressed length and an uncompressed one its plain length.
         *
         * `null` when there was no entity. Deliberately not part of the cross-leg comparison: two
         * independent JSON writers do not produce identical byte counts and gzip of two different byte
         * sequences differs again, so the AAP's exact treatment does not apply to it. It exists so a
         * gzip assertion can report the ratio it actually observed instead of asserting compression
         * happened and reporting nothing.
         */
        val wireBytes: Int?,
    )

    /**
     * Drive one request through one leg, on the calling thread, and capture everything.
     *
     * The three-arity Ring contract is honoured directly: one `respond` or one `raise`, never both and
     * never twice. A `raise` reaching this outermost `raise` is a harness failure rather than a
     * comparable outcome -- `catch-api-exceptions` is inside the onion and is supposed to have
     * converted it -- so it is reported with the throwable rather than folded into a response.
     */
    private fun dispatch(leg: Leg, request: Any): Capture = dispatch(leg, stackFor(leg), request)

    /**
     * As [dispatch], over a stack the caller composed.
     *
     * Region 16's injected-failure scenario needs a stack whose leaf fails on demand, and it must be
     * composed by [composeStack] so that everything ABOVE the leaf -- the boundary, `+auth`, the route
     * map and the whole middleware onion -- is the production composition rather than a subset chosen
     * for the occasion. Separating the stack from the leg is what lets that scenario reuse this
     * function's Ring-contract enforcement and capture logic instead of duplicating them.
     */
    private fun dispatch(leg: Leg, stack: IFn, request: Any): Capture {
        val inner = InnerRecord()
        val responses = mutableListOf<Any?>()
        val raised = mutableListOf<Any?>()
        currentInner.set(inner)
        try {
            stack.invoke(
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

    /**
     * Drive one request through one leg and return the failure that escaped the WHOLE composed stack.
     *
     * The counterpart to [dispatch], for the single outcome [dispatch] deliberately refuses to fold
     * into a response: a throw no middleware converts. `mw.json/wrap-json-body` sits further OUT in
     * the onion than `mw.exceptions/catch-uncaught-exceptions`
     * (`src/metabase/server/handler.clj:82-89`), so a body the HOST's own parser refuses escapes
     * `make-handler` unconverted, and the status a client sees for it is written by the servlet
     * adapter above -- which this harness does not compose. Comparing the escaping failure leg to leg
     * is what that case has instead of a response, and it is a real comparison: the two stacks differ
     * only in the mounted leaf, so an identical escape with no leaf activity on either side is the
     * assertion that the host refused and neither implementation was entered.
     *
     * Fails the test if the stack answered rather than threw, or if the mounted handler was reached:
     * either would mean the case is no longer measuring a refusal that happens above the route map.
     */
    private fun escapingRefusal(leg: Leg, request: Any): Throwable {
        val inner = InnerRecord()
        val answered = mutableListOf<Any?>()
        val raised = mutableListOf<Any?>()
        currentInner.set(inner)
        val escaped: Throwable? = try {
            stackFor(leg).invoke(
                request,
                object : AFn() {
                    override fun invoke(response: Any?): Any? {
                        answered.add(response)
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
            null
        } catch (throwable: Throwable) {
            throwable
        } finally {
            currentInner.remove()
        }
        if (escaped == null) {
            val outcome = when {
                answered.isNotEmpty() -> "responded ${render(answered.first())}"
                raised.isNotEmpty() -> "raised ${render(raised.first())}"
                else -> "neither responded nor raised"
            }
            fail("The ${leg.label} leg $outcome; this case exists for a refusal that escapes the stack.")
        }
        if (inner.responses.isNotEmpty() || inner.raised.isNotEmpty()) {
            fail(
                "The ${leg.label} leg's mounted handler was entered before the refusal, so the host " +
                    "did not refuse the request above the route map as this case requires.",
            )
        }
        return escaped
    }

    private fun capture(leg: Leg, inner: InnerRecord, response: Any?): Capture {
        val reachedLeaf = inner.responses.isNotEmpty() || inner.raised.isNotEmpty()
        val declined = inner.responses.size == 1 && inner.responses.single() == null
        val status = requireInteger(ringValue(response, statusKey), "${leg.label} response :status")
        val headers = readHeaders(leg, ringValue(response, headersKey))
        val wire = readWireBody(leg, ringValue(response, bodyKey))
        val text = decodeEntity(leg, headers, wire)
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
        return Capture(
            leg = leg,
            declined = declined,
            reachedLeaf = reachedLeaf,
            status = status,
            headers = headers,
            text = text,
            body = body,
            bodyKind = bodyKind,
            innerFailure = inner.raised.firstOrNull() as? Throwable,
            wireBytes = wire?.size,
        )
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
     * The response entity as the bytes that go on the wire, before any content decoding.
     *
     * The two legs deliver it differently and both are read here rather than normalized away: the
     * retained side's collection body has been turned into a `PipedInputStream` by
     * `wrap-streamed-json-response` (`src/metabase/server/middleware/json.clj:60-67`), and the ported
     * side's is the [InputStream] `RingTypes` wraps around the module's bytes. `wrap-gzip` may then have
     * replaced either with a `PipedInputStream` of GZIP bytes, which is why this reads BYTES and leaves
     * the decoding to [decodeEntity]: decoding here would have to guess at the encoding, and reading
     * text would make the compressed length unobservable.
     *
     * A `String` body -- every plain-text refusal -- is taken as UTF-8, and so is any other
     * `CharSequence`, which is what a deferred i18n string is once `wrap-streamed-json-response` has
     * declined to treat it as a collection. Neither is ever compressed: `wrap-gzip`'s predicate
     * requires a `String` longer than 200 characters, and every refusal body here is shorter.
     *
     * Anything else is a shape neither leg is supposed to produce, so it fails loudly rather than
     * being coerced: a `toString` fallback here would turn an unexpected body into text on BOTH legs
     * and the comparison would pass while nobody knew what had been compared.
     */
    private fun readWireBody(leg: Leg, raw: Any?): ByteArray? = when (raw) {
        null -> null
        is String -> raw.toByteArray(StandardCharsets.UTF_8)
        is ByteArray -> raw
        is InputStream -> raw.use { it.readBytes() }
        is CharSequence -> raw.toString().toByteArray(StandardCharsets.UTF_8)
        else -> fail("The ${leg.label} response's :body is ${render(raw)}, which is neither text, bytes nor a stream.")
    }

    /**
     * The entity as text, gunzipped first when the response says it is compressed.
     *
     * `wrap-gzip` sets `Content-Encoding: gzip` and hands the compressed stream on
     * (`ring.middleware.gzip/gzipped-response`), so a harness that read those bytes as UTF-8 would
     * compare two blobs of binary noise -- which would agree only by accident and disagree for reasons
     * that have nothing to do with the port. Decoding by the header the response itself carries keeps
     * the structural comparison in [compare] operating on JSON on both legs, whether or not either was
     * compressed, while [compareHeaders] holds the two legs to the same `Content-Encoding`.
     *
     * The magic-byte check is not belt-and-braces. It is what distinguishes "this leg compressed" from
     * "this leg claimed to compress", and a `Content-Encoding` header over uncompressed bytes is a real
     * failure mode for anything that sets the header by hand rather than letting the middleware do it.
     */
    private fun decodeEntity(leg: Leg, headers: Map<String, String>, wire: ByteArray?): String? {
        if (wire == null) return null
        val encoding = headers[CONTENT_ENCODING_HEADER]
        if (encoding == null) return String(wire, StandardCharsets.UTF_8)
        if (encoding != GZIP_ENCODING) {
            fail(
                "The ${leg.label} response declared `$CONTENT_ENCODING_HEADER: $encoding`. The composed " +
                    "stack's only content encoding is gzip (`src/metabase/server/handler.clj:110`), so " +
                    "this harness cannot decode the entity and must not guess.",
            )
        }
        assertTrue(
            wire.size >= 2 &&
                wire[0].toInt() and 0xff == GZIP_MAGIC_FIRST &&
                wire[1].toInt() and 0xff == GZIP_MAGIC_SECOND,
            "The ${leg.label} response declared `$CONTENT_ENCODING_HEADER: $GZIP_ENCODING` but its " +
                "${wire.size} body bytes do not begin with the GZIP magic number. The header and the " +
                "entity disagree.",
        )
        return GZIPInputStream(ByteArrayInputStream(wire)).use {
            String(it.readBytes(), StandardCharsets.UTF_8)
        }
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
     * header the composed stack sets -- and `Content-Encoding`, added here.
     *
     * `Content-Encoding` is compared because the two legs are required to negotiate transport
     * compression identically, and because they once did not: with a bare `byte[]` response body the
     * ported leg matched none of `wrap-gzip`'s four body types
     * (`ring.middleware.gzip/gzip-response`), so it answered a gzip-advertising client with no
     * `Content-Encoding` and 779,023 bytes where the retained leg answered `gzip` and 13,500 -- 57.7x
     * on H2 and 58.3x on PostgreSQL and MySQL for identical decoded JSON. The header was outside this
     * allow-list at the time, which is exactly why nothing here reported it. It is inside now.
     *
     * `Date`, `Content-Length` and `Server` are excluded because the AAP excludes them. Three more
     * are excluded for a reason of this harness's own, stated so the exclusion is not mistaken for
     * the AAP's: `Last-Modified` is `(t/zoned-date-time)` at response time
     * (`src/metabase/server/middleware/security.clj:54`), `Content-Security-Policy` embeds a
     * per-request nonce (`:594`), and `Set-Cookie` carries a random browser id. All three differ
     * between two runs of the SAME leg, so comparing them would measure the clock rather than the
     * port. None of the three is `Cache-Control`, `Content-Type`, `Content-Encoding` or `X-`prefixed,
     * so the allow-list already excludes them; the filter states them anyway so a future reader does
     * not have to re-derive why they are absent.
     *
     * `Accept` is admitted as a fourth name, and it is an addition of this harness's rather than the
     * AAP's. Nothing in the retained stack sets an `Accept` RESPONSE header, but Spring's
     * `HttpMediaTypeNotAcceptableException` and `HttpMediaTypeNotSupportedException` handling does,
     * so admitting it makes a Kotlin 406 or 415 fail the comparison on its header as well as on its
     * status. That redundancy is deliberate: it means a future change that turns one of those into a
     * different status but keeps the header cannot pass unnoticed.
     */
    private fun allowListedHeaders(capture: Capture): Map<String, String> =
        capture.headers.filterKeys { name ->
            (
                name == "content-type" ||
                    name == CONTENT_ENCODING_HEADER ||
                    name == "cache-control" ||
                    name == ACCEPT_HEADER ||
                    name.startsWith("x-")
                ) &&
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

    /**
     * A client advertising `Accept-Encoding: gzip` must be answered identically by both legs --
     * including the transport compression the host's own middleware applies.
     *
     * This is the one scenario that exercises `wrap-gzip`, and it is here rather than in a unit test
     * because only the composed stack can exercise it: `composeStack` builds each leg through
     * `make-handler`, which applies the whole middleware onion including `wrap-gzip`
     * (`src/metabase/server/handler.clj:110`, `:121-127,143-148`). Every other scenario in this file
     * omits `Accept-Encoding` entirely, which is precisely why a 57.7x-58.3x wire-size divergence
     * survived this harness once already: `gzip-response` compresses a `200` whose body is a long
     * `String`, a flushable `seq?`, a `java.io.InputStream` or a `File` and nothing else, and the
     * ported leg's `byte[]` body matched none of the four while the retained leg's collection body had
     * already become a `PipedInputStream` (`src/metabase/server/middleware/json.clj:49-68`).
     *
     * Three assertions, and the first two are per leg rather than cross-leg on purpose -- two legs that
     * both stopped compressing would agree, and agreement is not the contract:
     *
     *  1. each leg sets `Content-Encoding: gzip`, whose bytes [decodeEntity] then verifies begin with
     *     the GZIP magic number, so a header set over uncompressed bytes fails too;
     *  2. each leg's compressed payload is materially smaller than the JSON it carries, which is what
     *     the client actually gains and what was lost;
     *  3. [compare] holds the two legs to the same `Content-Encoding` -- now inside
     *     [allowListedHeaders] -- and to the same decoded rows, so the compression cannot have altered
     *     the entity.
     *
     * The fixture is twelve cards carrying [COMPRESSIBLE_DESCRIPTION], which makes the JSON large
     * enough for the ratio to be meaningful and repetitive enough for it to be unambiguous. Size is
     * not what triggers compression here -- an `InputStream` body has no threshold, so even the empty
     * array is compressed -- but a ratio assertion needs a payload worth compressing.
     */
    @Test
    @DisplayName("GET /api/bookmark with Accept-Encoding: gzip is compressed identically on both legs")
    fun gzipNegotiationAgreesOnBothLegs() {
        val specs = (0 until COMPRESSIBLE_ROW_COUNT).map { index ->
            FixtureSpec(
                kind = "card",
                name = "gzip card $index",
                createdAtOffset = 10L + index,
                ordering = index.toLong(),
                description = COMPRESSIBLE_DESCRIPTION,
            )
        }
        val normalized = Leg.entries.map { leg ->
            withListFixture(specs) { fixture ->
                val capture = dispatch(
                    leg,
                    request("get", URI_ROOT, rastaToken, acceptEncoding = GZIP_ENCODING),
                )
                assertEquals(
                    GZIP_ENCODING,
                    capture.headers[CONTENT_ENCODING_HEADER],
                    "${leg.label}: a 200 answered to a client advertising `$GZIP_ENCODING` must carry " +
                        "`$CONTENT_ENCODING_HEADER: $GZIP_ENCODING`. `wrap-gzip` compresses only a " +
                        "String longer than 200 characters, a flushable seq, a java.io.InputStream or a " +
                        "File, so a body of any other type -- a bare byte[] among them -- silently " +
                        "bypasses it. The response headers were ${capture.headers.keys.sorted()}.",
                )
                val wireBytes = capture.wireBytes
                    ?: fail("${leg.label}: the gzip scenario's 200 carried no entity at all.")
                val decodedBytes = capture.text.orEmpty().toByteArray(StandardCharsets.UTF_8).size
                assertTrue(
                    wireBytes * GZIP_MIN_RATIO < decodedBytes,
                    "${leg.label}: $wireBytes wire bytes against $decodedBytes decoded bytes is a ratio " +
                        "below ${GZIP_MIN_RATIO}x, so this response was not meaningfully compressed even " +
                        "though it declared `$GZIP_ENCODING`.",
                )
                assertEquals(
                    COMPRESSIBLE_ROW_COUNT,
                    (capture.body as List<*>).size,
                    "${leg.label}: decompression must yield every fixture row, unaltered.",
                )
                normalizeList(capture, fixture)
            }
        }
        compare("GET $URI_ROOT (Accept-Encoding: gzip)", OK, normalized[0], normalized[1])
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
     * Every JSON nesting depth a client can reach, compared leg to leg.
     *
     * QA P5-2, and two independent limits meet on it. The host parses the body before the route map
     * with Jackson 2.21.5 through Cheshire (`src/metabase/server/middleware/json.clj:93-103`), whose
     * maximum nesting depth is 1000; Jackson 3.1.4, which the module carries, defaults to 500. A body
     * between the two was accepted by the host, handed on, and then refused by the module -- with a
     * body claiming a key was missing that was not. `config/JacksonConfig.kt` raises the module's
     * limit to the host's; these rows are the measurement.
     *
     * ## The depths, and why each one is here
     *
     * Measured on a running retained instance: 499, 500 and 999 all answer 204, 999 with an invalid
     * entry answers the ordinary validation 400, and 1000 is refused by the HOST -- an empty 500 --
     * before any handler is reached. The first four are the rows here. 499 is the control that passed
     * before the fix, 500 is the first depth that failed, 999 is the deepest a client can get through
     * the host, and the invalid-entry row is the one that proves the diagnostic re-read reaches the
     * value at that depth as well.
     *
     * ## Where depth 1000 is asserted instead, and why it cannot be a row here
     *
     * [hostRefusesADeeperBodyThanItsOwnLimitBeforeEitherLegIsEntered] carries it, because at that
     * depth there is no response to compare. The host's own parser throws while reading the body, and
     * `mw.json/wrap-json-body` sits further OUT in the onion than
     * `mw.exceptions/catch-uncaught-exceptions` (`src/metabase/server/handler.clj:82-89`, whose list
     * is entered bottom-to-top), so no Ring middleware converts that throw: it escapes `make-handler`
     * unconverted and the empty 500 a client receives is written by the servlet adapter above it,
     * which this harness does not compose. The comparable outcome there is the escaping refusal
     * itself, which is what that test compares.
     *
     * ## The one thing this leg exercises that no unit test can
     *
     * The nesting is on an IGNORED member, so `orderings` stays valid and only the parser can refuse
     * the request -- but on this path the module is not handed the client's bytes. `wrap-json-body`
     * parses them and compat re-encodes the parsed value, and Cheshire's writer recurses once per
     * level: at depth 999 that needs more stack than a JVM thread has by default, which is why the
     * ported leg answered a sanitized 500 there before
     * `backend/clojure-compat/src/main/kotlin/metabase/compat/RingTypes.kt` gained its deep-stack
     * recovery. These rows run through that seam on the test worker's own thread, so a regression in
     * either half -- the parser limit or the re-encode -- fails here.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: every JSON nesting depth, compared by equality")
    fun putOrderingAgreesAtEveryNestingDepth(): List<DynamicNode> =
        listOf(
            Triple("nesting 499, below Jackson 3's old default", deeplyNestedBody(499, "[]"), NO_CONTENT),
            Triple("nesting 500, Jackson 3's old default", deeplyNestedBody(500, "[]"), NO_CONTENT),
            Triple("nesting 999, the deepest the host hands on", deeplyNestedBody(999, "[]"), NO_CONTENT),
            Triple(
                "nesting 999 with an invalid entry",
                deeplyNestedBody(999, """[{"type":"card","item_id":1.5}]"""),
                BAD_REQUEST,
            ),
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
     * Depth 1000: the HOST refuses the body, identically for both legs, before either is entered.
     *
     * QA P5-2's ceiling case. [HOST_MAX_NESTING_DEPTH] arrays inside the request object is 1001 levels,
     * one past what Jackson 2.21.5 allows, so `parse*` throws a `StreamConstraintsException` inside
     * `mw.json/wrap-json-body` while reading the bytes. That middleware is further OUT in the onion
     * than `mw.exceptions/catch-uncaught-exceptions` (`src/metabase/server/handler.clj:82-89`), so the
     * throw escapes `make-handler` unconverted; the empty 500 a client sees for it -- measured on a
     * running retained instance -- is written by the servlet adapter this harness does not compose.
     * The escaping refusal is therefore the outcome, and [escapingRefusal] is what captures it.
     *
     * ## What is asserted, which is the property the P5-2 fix could have broken
     *
     * `config/JacksonConfig.kt` raises the MODULE's `maxNestingDepth` from Jackson 3's default of 500
     * to the host's 1000. Raising it too FAR would be invisible in a status, because the module would
     * simply never be handed a body this deep -- so what is asserted here is where the refusal
     * happens: the same failure class with the same message escapes both legs, and the probe recorded
     * no activity at either mounted handler. A module whose ceiling had been left at 500 is caught by
     * the 500 and 999 rows of [putOrderingAgreesAtEveryNestingDepth] instead; together the two cover
     * the interval from below Jackson 3's old default to past the host's own.
     *
     * No fixture wraps this, and deliberately: neither implementation is entered, so there is nothing
     * a leg could have written, and the leaf-activity assertion states that directly rather than
     * inferring it from a row count.
     */
    @Test
    @DisplayName("PUT /api/bookmark/ordering: a body deeper than the host allows never reaches either leg")
    fun hostRefusesADeeperBodyThanItsOwnLimitBeforeEitherLegIsEntered() {
        val body = deeplyNestedBody(HOST_MAX_NESTING_DEPTH, "[]")
        val refusals = Leg.entries.associateWith { leg ->
            escapingRefusal(leg, request("put", URI_ORDERING, rastaToken, body))
        }
        val retained = refusals.getValue(Leg.RETAINED)
        val ported = refusals.getValue(Leg.PORTED)
        assertEquals(
            retained.javaClass.name,
            ported.javaClass.name,
            "The two legs were refused by different failures, so the refusal is no longer the host's.",
        )
        assertEquals(
            retained.message,
            ported.message,
            "The two legs were refused with different messages, so the refusal is no longer the host's.",
        )
        assertTrue(
            retained.javaClass.name.endsWith("StreamConstraintsException"),
            "The refusal is ${retained.javaClass.name}: expected the host's JSON parser to refuse the " +
                "depth, not something else to fail while handling it.",
        )
        val message = retained.message ?: fail("The host's nesting refusal carried no message.")
        assertTrue(
            message.contains("nesting depth") && message.contains("$HOST_MAX_NESTING_DEPTH"),
            "The refusal message is \"$message\": expected the host's nesting limit of " +
                "$HOST_MAX_NESTING_DEPTH, which is the ceiling `config/JacksonConfig.kt` matches.",
        )
    }

    /**
     * A `PUT /ordering` body with an undeclared member nested [depth] arrays deep.
     *
     * The nesting hangs off a member the schema ignores, so the depth is the only thing under test.
     * Built with a `StringBuilder` because these bodies reach two thousand brackets.
     *
     * @param depth how many arrays to nest the ignored member inside.
     * @param orderings the `orderings` value as JSON source text.
     */
    private fun deeplyNestedBody(depth: Int, orderings: String): String {
        val builder = StringBuilder(2 * depth + orderings.length + 32)
        builder.append("{\"orderings\":").append(orderings).append(",\"junk\":")
        repeat(depth) { builder.append('[') }
        builder.append('1')
        repeat(depth) { builder.append(']') }
        return builder.append('}').toString()
    }

    /**
     * Every integral `item_id` form the retained decoder ACCEPTS: same 204, and the same row written.
     *
     * QA P5-1. `ms/PositiveInt` is `[:int {:min 1}]`, and `[:int]`'s DECODER runs before its
     * validator: `mt/json-transformer` maps it to `-number->long` (`malli/transform.cljc:99-103`),
     * composed into the endpoint's decode transformer at `src/metabase/api/macros.clj:305-319`, which
     * rewrites any number equal to its own `Math/round` into that `Long`. So every form below is an
     * integer to the retained schema, and the retained leg stores the rewritten value -- measured as
     * 204 for all seven on a running retained instance.
     *
     * ## Why these seven are not rows of the equality factory below
     *
     * A 204 carries no body. Comparing responses would therefore pass for a leg that accepted `1e3`
     * and wrote `1`, or `999`, or nothing at all -- which is precisely the failure mode a decoder
     * introduces. Each leg's row is read back from `bookmark_ordering` inside its own fixture
     * transaction, by `(user_id, item_id)`, and the count of the user's ordering rows is asserted as
     * well so that a leg writing an EXTRA row fails here rather than in whatever later case first
     * reads the ordering. The response comparison is kept on top of that, so acceptance parity and
     * storage parity are both asserted rather than one standing in for the other.
     *
     * ## The seam, stated because two of these rows cannot survive it
     *
     * `wrap-json-body` parses the body before the route map and compat re-encodes the parsed value
     * (`src/metabase/server/middleware/json.clj`, `RingTypes.reEncodedBody`), so the module never sees
     * `1e3`: it sees Cheshire's rendering of the `Double`, which is `1000.0`. Both legs are fed the
     * CLIENT's bytes here, so each spelling is still its own row -- the row is the client's contract,
     * and whether the form reaches the module intact is the host's business, not the caller's.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: every accepted integral `item_id` form, response and stored row")
    fun putOrderingAgreesOnEveryAcceptedItemIdForm(): List<DynamicNode> =
        listOf(
            Triple("an exponent `item_id`", "1e3", 1000L),
            Triple("an exponent `item_id`, upper-case E", "1E3", 1000L),
            Triple("an exponent `item_id`, explicit plus", "1e+3", 1000L),
            Triple("an `item_id` with a zero fraction", "1000.0", 1000L),
            Triple("an `item_id` of 1.0", "1.0", 1L),
            Triple("an `item_id` whose exponent cancels its fraction", "0.0000001e7", 1L),
            // The tail is already gone by the time any decoder sees the value, because Cheshire and
            // Jackson both parse a JSON float into a `Double`. Reading it as a `BigDecimal` would see
            // a fraction and answer 400, which is why the module reads it as a `Double`.
            Triple("an `item_id` beyond Double's precision", "1.00000000000000001", 1L),
        ).map { (label, literal, expectedItemId) ->
            DynamicTest.dynamicTest(label) {
                val body = """{"orderings":[{"type":"card","item_id":$literal}]}"""
                val normalized = Leg.entries.map { leg ->
                    withListFixture(emptyList()) {
                        val capture = dispatch(leg, request("put", URI_ORDERING, rastaToken, body))
                        assertEquals(
                            1L,
                            orderingRowCount(expectedItemId),
                            "${leg.label}: `item_id: $literal` must be stored as $expectedItemId -- the " +
                                "value the retained `[:int]` decoder produces, not the `Double` the " +
                                "parser produced and not a truncation of it.",
                        )
                        assertEquals(
                            1L,
                            orderingRowCount(null),
                            "${leg.label}: exactly one ordering row, so a leg that also wrote a row " +
                                "under some other id fails here.",
                        )
                        exact(capture)
                    }
                }
                compare("PUT $URI_ORDERING ($label)", NO_CONTENT, normalized[0], normalized[1])
            }
        }

    /**
     * The acting user's `bookmark_ordering` row count, inside the ambient fixture transaction.
     *
     * The counterpart of [ownedRowCounts], and deliberately not the same function: that one reads
     * OUTSIDE any transaction, because its job is to notice a fixture that committed. This one reads
     * inside, because its job is to see what the request under test just wrote and then let the
     * fixture roll it back. `AppDbDataSource` joins the ambient connection
     * (`backend/clojure-compat/src/main/kotlin/metabase/compat/AppDbDataSource.kt:265-267`), so both
     * legs' writes are visible here whichever implementation produced them.
     *
     * @param itemId the id to restrict to, or `null` to count every ordering row for the user.
     */
    private fun orderingRowCount(itemId: Long?): Long {
        val model: Any = ClojureRuntime.keyword("model", "BookmarkOrdering")
        val count: Any? = if (itemId == null) {
            countFn.invoke(model, userIdKey, rastaId)
        } else {
            countFn.invoke(model, userIdKey, rastaId, itemIdKey, itemId)
        }
        return requireInteger(count, "the acting user's bookmark_ordering row count")
    }

    /**
     * Every `PUT /ordering` body the two implementations answer, compared by EQUALITY.
     *
     * Every row is a measured baseline from `backend/bookmarks/PARITY.md` 10.6, including the ones
     * that section records as CLOSED: `item_id: 1.5` is rejected by both sides now that
     * `config/JacksonConfig.kt` disables float-to-int coercion, and the ten rows below the empty array
     * are the QA F4-3 cases that were pinned here as DEVIATIONS until
     * `web/BookmarkExceptionHandler` began recovering presence and value from the submitted document.
     * Asserting them here is what stops either implementation drifting away from an agreement that was
     * established by measurement rather than by construction.
     *
     * Full-body equality, not just the message: [exact] and [compare] hold the status, the
     * allow-listed headers, the top-level key set, the `errors` map, the nesting of
     * `specific-errors` and every value in it to equality. A row that only agreed on its humanized
     * message would fail here, which is the point of folding these ten in rather than keeping a
     * message-only assertion for them.
     *
     * The fifteen `item_id` lexical rows are QA P5-1, and they measure two things one factory can
     * hold together because both are decided by the same retained decoder: which forms are ACCEPTED
     * (an integral value in exponent or fraction form, stored decoded -- seven rows answering 204),
     * and how a form the decoder rewrites is REPORTED (`-1e3` as `-1000`, the string `"-5"` as `-5`
     * -- eight rows answering 400 whose full body, humanized clause included, must match). The
     * one family that CANNOT be asserted for equality is the non-finite pair, and it is pinned as a
     * measured deviation in [putOrderingDeviationsAreExactlyWhatParityRecords] rather than omitted.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: every measured validation body, compared by equality")
    fun putOrderingAgreesOnEveryMeasuredIdenticalCase(): List<DynamicNode> =
        listOf(
            Triple("an absent `orderings` key", "{}", BAD_REQUEST),
            Triple("an absent `item_id`", """{"orderings":[{"type":"card"}]}""", BAD_REQUEST),
            Triple("an absent `type`", """{"orderings":[{"item_id":1}]}""", BAD_REQUEST),
            Triple("an explicit null `orderings`", """{"orderings":null}""", BAD_REQUEST),
            Triple(
                "an explicit null `item_id`",
                """{"orderings":[{"type":"card","item_id":null}]}""",
                BAD_REQUEST,
            ),
            Triple("an explicit null `type`", """{"orderings":[{"type":null,"item_id":1}]}""", BAD_REQUEST),
            Triple("a `type` outside the enum", """{"orderings":[{"type":"CARD","item_id":1}]}""", BAD_REQUEST),
            Triple("a numeric `type`", """{"orderings":[{"type":7,"item_id":1}]}""", BAD_REQUEST),
            Triple("a boolean `type`", """{"orderings":[{"type":true,"item_id":1}]}""", BAD_REQUEST),
            Triple("a string where an array belongs", """{"orderings":"nope"}""", BAD_REQUEST),
            Triple("a fractional `item_id`", """{"orderings":[{"type":"card","item_id":1.5}]}""", BAD_REQUEST),
            Triple(
                "an `item_id` beyond Long",
                """{"orderings":[{"type":"card","item_id":99999999999999999999}]}""",
                BAD_REQUEST,
            ),
            Triple("a string `item_id`, coerced", """{"orderings":[{"type":"card","item_id":"12"}]}""", NO_CONTENT),
            // ------------------------------------------------------------------------------------
            // QA P5-1: `[:int]` DECODES before it validates, so an integral value written in
            // floating-point form is ACCEPTED and stored decoded, and a value the decoder rewrites is
            // REPORTED in its rewritten form. `mt/json-transformer`'s `-number->long`
            // (`malli/transform.cljc:99-103`) composed at `src/metabase/api/macros.clj:305-319`;
            // every status and every `received:` clause below was measured on a running retained
            // instance before it was written here.
            //
            // The rows here are the eight the decoder LEAVES ALONE, so both legs answer 400 and the
            // whole body -- humanized clause included -- must be identical. The seven forms the
            // decoder rewrites answer 204, where a response comparison alone would be satisfied by a
            // leg that decoded to the wrong number, so they live in
            // [putOrderingAgreesOnEveryAcceptedItemIdForm], which reads the row back.
            // ------------------------------------------------------------------------------------
            Triple(
                "an `item_id` outside Long, in exponent form",
                """{"orderings":[{"type":"card","item_id":1e19}]}""",
                BAD_REQUEST,
            ),
            Triple(
                "a negative exponent `item_id`",
                """{"orderings":[{"type":"card","item_id":-1e3}]}""",
                BAD_REQUEST,
            ),
            Triple("a zero exponent `item_id`", """{"orderings":[{"type":"card","item_id":0e0}]}""", BAD_REQUEST),
            Triple(
                "an `item_id` too small to be non-zero",
                """{"orderings":[{"type":"card","item_id":1e-400}]}""",
                BAD_REQUEST,
            ),
            Triple(
                "a negative string `item_id`",
                """{"orderings":[{"type":"card","item_id":"-5"}]}""",
                BAD_REQUEST,
            ),
            Triple("a zero string `item_id`", """{"orderings":[{"type":"card","item_id":"0"}]}""", BAD_REQUEST),
            Triple(
                "a non-numeric string `item_id`",
                """{"orderings":[{"type":"card","item_id":"abc"}]}""",
                BAD_REQUEST,
            ),
            Triple(
                "a fractional string `item_id`",
                """{"orderings":[{"type":"card","item_id":"1.5"}]}""",
                BAD_REQUEST,
            ),
            Triple(
                "an undeclared key, dropped",
                """{"orderings":[{"type":"card","item_id":1,"junk":2}]}""",
                NO_CONTENT,
            ),
            Triple("an empty `orderings` array", """{"orderings":[]}""", NO_CONTENT),
            // The remaining QA F4-3 cases: a container given something other than an array, where no
            // Jackson exception carried the value at all so all three reported `nil` before the
            // submitted document became the source of it. The other seven F4-3 cases -- an explicit
            // `null` at each of the three levels, a numeric and a boolean `type`, a string where the
            // array belongs, and an `item_id` beyond `Long` (bare digits, because the retained decoder
            // yields `java.math.BigInteger` and Clojure suffixes `N` only for its own `BigInt`) --
            // are rows of this same factory ABOVE, and are deliberately not repeated here: a dynamic
            // case is reported as `(classname, display name)`, so a second row with the same label
            // would give two executions one identity in the JUnit XML.
            Triple("an empty object where an array belongs", """{"orderings":{}}""", BAD_REQUEST),
            Triple("a populated object where an array belongs", """{"orderings":{"a":1}}""", BAD_REQUEST),
            Triple("an array where an element map belongs", """{"orderings":[[1,2]]}""", BAD_REQUEST),
            // ------------------------------------------------------------------------------------
            // QA Issue 1: a top-level NON-OBJECT body. The retained arm is
            // `(let [params (or params {})] …)` (`src/metabase/api/macros.clj:399-425`), so a body
            // that decoded successfully and is not a map survives the `or` and the map schema refuses
            // the WHOLE value -- at an empty path, where `me/humanize` returns a top-level VECTOR of
            // messages and `invalid-params-errors` leaves `errors` as `{}`. Both top-level values
            // therefore change JSON TYPE relative to every row above, which is exactly why these are
            // equality rows and not message rows: `exact`/`compare` hold the key set, the JSON type of
            // every value and both values themselves.
            //
            // The ported leg answered a `missing required key` at `orderings` for every one of these
            // until `BookmarkValidationErrors.rootRefusalOf` was added: Jackson raises its
            // `MismatchedInputException` at the root, so its reference chain is empty and the
            // translation fell through to the absent-key failure (PARITY.md 10.15).
            //
            // The last two rows are the CONTROLS, and they are the trap in this finding. JSON `null`
            // and JSON `false` must keep the absent-key envelope, because `false` is FALSEY in Clojure
            // -- so `(or false {})` is `{}` -- while `0` and `""` are truthy and are root refusals.
            // A fix that treated every non-object body alike would pass the rows above and break these.
            // ------------------------------------------------------------------------------------
            Triple("a top-level array of ordering objects", """[{"type":"card","item_id":1}]""", BAD_REQUEST),
            Triple("a top-level nested array", """[[{"type":"card","item_id":1}]]""", BAD_REQUEST),
            Triple(
                "a top-level array of two ordering objects",
                """[{"type":"card","item_id":1},{"type":"dashboard","item_id":2}]""",
                BAD_REQUEST,
            ),
            Triple("a top-level empty array", "[]", BAD_REQUEST),
            Triple("a top-level array of scalars", "[1,2]", BAD_REQUEST),
            Triple("a top-level array carrying a JSON null", "[null]", BAD_REQUEST),
            Triple(
                "a top-level array of an object with an unreadable key",
                """[{"a b":1,"z":[true,null,2.5]}]""",
                BAD_REQUEST,
            ),
            Triple("a top-level number", "42", BAD_REQUEST),
            Triple("a top-level zero, which Clojure reads as truthy", "0", BAD_REQUEST),
            Triple("a top-level negative number", "-3", BAD_REQUEST),
            Triple("a top-level float", "1.5", BAD_REQUEST),
            Triple("a top-level integer beyond Long", "99999999999999999999", BAD_REQUEST),
            Triple("a top-level boolean true", "true", BAD_REQUEST),
            Triple("a top-level boolean false, which Clojure reads as falsey", "false", BAD_REQUEST),
            Triple("a top-level JSON null", "null", BAD_REQUEST),
            // ------------------------------------------------------------------------------------
            // The four top-level JSON STRINGS. These were the residual of QA Issue 1 and were PINNED
            // as a divergence here until 2026-08-28, because the defect was in the SEAM rather than in
            // the module: `wrap-json-body` decodes such a body to a `java.lang.String`
            // (`src/metabase/server/middleware/json.clj:93-103`) and
            // `metabase.compat.RingTypes.requestBody` forwarded a `String` :body as its RAW characters
            // -- handing the module `str` without the quotes, and ZERO bytes for `""`, which is
            // indistinguishable from a request with no body at all. `requestBody` now applies the
            // middleware's OWN media-type test and re-encodes a `String` under
            // `^application/(.+?\+)?json`, so these are ordinary equality rows like the rest of the
            // family (PARITY.md 10.16, now CLOSED).
            //
            // The last two are the values most likely to be re-encoded WRONGLY rather than not at all:
            // one carries every character the retained `pr-str` escapes -- and JSON and Clojure spell
            // `"`, `\` and a tab identically, so the source text and the retained rendering coincide --
            // and one carries a BMP character and an astral surrogate pair, which the host's encoder
            // emits as itself rather than escaping.
            // ------------------------------------------------------------------------------------
            Triple("a top-level string", "\"str\"", BAD_REQUEST),
            Triple("a top-level empty string, which Clojure reads as truthy", "\"\"", BAD_REQUEST),
            Triple(
                "a top-level string carrying quotes, a backslash and a tab",
                "\"with \\\"quotes\\\" and \\\\ backslash and \\ttab\"",
                BAD_REQUEST,
            ),
            Triple(
                "a top-level string carrying non-ASCII and an astral character",
                "\"unicode: h\\u00e9llo \\ud83d\\ude00\"",
                BAD_REQUEST,
            ),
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
     * The remaining accepted deviation of `backend/bookmarks/PARITY.md` 10.11, asserted as the
     * bodies each side is measured as producing -- different for the two rows that carry an
     * `orderings` form field, identical for the control that does not.
     *
     * Skipping it would leave the harness silent about the one part of the wire format that is
     * knowingly not identical; asserting equality outright would fail. So each case pins BOTH sides to
     * what 10.11 records, which means a leg that changes -- in either direction, including one that
     * "fixes" the deviation without updating the document -- fails here with the document cited.
     * Status, envelope shape and the `errors` map are compared for equality as usual; only the one
     * recorded message is allowed to differ, and only where 10.11 says it does.
     *
     * The three earlier entries this factory carried (PARITY 10.3 to 10.5, ten cases) are gone from
     * here because they are no longer deviations: they now assert full-body EQUALITY in
     * [putOrderingAgreesOnEveryMeasuredIdenticalCase]. Leaving them pinned as differences after
     * closing them would have been the worst of both -- a green suite asserting the divergence it had
     * just removed.
     *
     * The two non-finite `item_id` rows are the same kind of entry for a divergence the module cannot
     * close from inside itself: the host's own re-encode destroys the distinction the retained
     * humanizer prints, and each case says exactly where and why. They are measured, not inherited --
     * `PARITY.md` is outside the file set this change may write to, so the measurement and the
     * reasoning live here and in the group's resolution report rather than in that document.
     */
    @TestFactory
    @DisplayName("PUT /api/bookmark/ordering: the recorded deviations, pinned on both sides")
    fun putOrderingDeviationsAreExactlyWhatParityRecords(): List<DynamicNode> =
        putOrderingDeviationCases.map { case ->
            DynamicTest.dynamicTest(case.label) {
                val captures = Leg.entries.associateWith { leg ->
                    withListFixture(emptyList()) {
                        dispatch(
                            leg,
                            request(
                                "put",
                                URI_ORDERING,
                                rastaToken,
                                json = case.body,
                                contentType = case.contentType,
                            ),
                        )
                    }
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
     * The three form-encoded `PUT /ordering` bodies PARITY.md 10.11 records, as data: two whose
     * refusal differs between the legs, and one control that is identical on both.
     *
     * Held apart from the factory above so the case list and the assertion change for different
     * reasons: a reader checking WHICH deviations are pinned reads only this, and a reader checking
     * HOW they are pinned reads only the factory. The messages below were measured on the leg each is
     * attributed to, not read off a schema -- the second and third rows against two running instances
     * on 2026-08-26, one per implementation, over the same PostgreSQL application database.
     *
     * The control matters as much as the deviations. Without it the pinned rows could be read as "the
     * form media type diverges", which is not what was measured: the media type alone agrees, and the
     * divergence appears only where `wrap-params` has an `orderings` field to hand the retained schema.
     * Pinning the negative case is what makes that boundary an assertion instead of a claim.
     *
     * ## Why a form-encoded body diverges, and why closing it is not this module's to do
     *
     * `wrap-params` runs BEFORE `wrap-json-body` in the retained chain
     * (`src/metabase/server/handler.clj`), so a form-encoded entity is parsed into `:form-params`
     * whatever the JSON middleware then decides. `request-body` prefers those parameters over the
     * body (`src/metabase/api/macros.clj:607-609`), so the retained endpoint is handed the form's
     * own key/value pairs and the schema reports what it finds there.
     *
     * The ported seam has no equivalent: `servlet/HostServletRequest` reproduces
     * `parse-json-or-exc`'s rule alone (`src/metabase/server/middleware/json.clj:93-103`), presenting
     * a media type the rule refuses as an EMPTY JSON entity, so the schema reports an absent
     * `orderings` key. Both legs answer 400 with the identical envelope and the identical `errors`
     * map; only the humanized message differs, and only for this one media type.
     *
     * Reproducing `wrap-params` at the seam -- synthesizing a JSON object out of form fields -- would
     * mean the adapter inventing a body the client did not send, for a media type no `/api/bookmark`
     * client uses and which the OpenAPI document does not offer. That is a larger change than the
     * divergence it removes, so it is recorded here rather than made. This row is not in the QA
     * matrix; it was found while closing F4-2 and is measured rather than left as a suspicion.
     */
    private val putOrderingDeviationCases: List<DeviationCase> = listOf(
        DeviationCase(
            label = "a form-encoded body carrying an `orderings` field (PARITY 10.11)",
            body = "orderings=nope",
            contentType = FORM_CONTENT_TYPE,
            path = listOf("orderings"),
            retainedMessage = "invalid type, received: \"nope\"",
            portedMessage = "missing required key, received: nil",
        ),
        DeviationCase(
            label = "a form-encoded body carrying an EMPTY `orderings` field (PARITY 10.11)",
            body = "orderings=",
            contentType = FORM_CONTENT_TYPE,
            path = listOf("orderings"),
            // `wrap-params` yields `{:orderings ""}` for a valueless field, so the retained schema
            // reports the empty STRING it was handed -- a different message from the row above, which
            // is why one pinned case would not have covered this one.
            retainedMessage = "invalid type, received: \"\"",
            portedMessage = "missing required key, received: nil",
        ),
        DeviationCase(
            label = "a non-finite `item_id`, which the host's re-encode makes unobservable (QA P5-1)",
            body = """{"orderings":[{"type":"card","item_id":1e400}]}""",
            path = listOf("orderings", "0", "item_id"),
            // The retained handler receives the PARSED value, a `Double` infinity, and `pr-str` spells
            // it `##Inf`. The module receives BYTES, and the bytes it receives are not the client's:
            // `wrap-json-body` parses `1e400` into that same infinity and compat re-encodes it with the
            // host's own Cheshire, whose `QUOTE_NON_NUMERIC_NUMBERS` renders a non-finite `Double` as
            // the JSON STRING `"Infinity"` -- verified against cheshire 6.2.0 and jackson 2.21.5. So
            // the module is handed a string, indistinguishable from a client that sent one, and reports
            // it as the string it is. Closing this would mean either emitting non-standard JSON at the
            // seam or mapping three specific strings to numbers, and the second would BREAK the
            // genuine-string rows that agree today (`item_id: "Infinity"` is measured identical on both
            // legs). Both sides are pinned instead: the status, the envelope and the `errors` map are
            // still compared for equality, and only this one diagnostic clause differs.
            retainedMessage = "value must be an integer greater than zero., received: ##Inf",
            portedMessage = "value must be an integer greater than zero., received: \"Infinity\"",
        ),
        DeviationCase(
            label = "a negative non-finite `item_id`, the same seam in the other direction (QA P5-1)",
            body = """{"orderings":[{"type":"card","item_id":-1e400}]}""",
            path = listOf("orderings", "0", "item_id"),
            // Both spellings are pinned because they are produced by different branches of `pr-str` and
            // of Cheshire's non-numeric handling; a leg that got one right and the other wrong would
            // pass a single-row assertion.
            retainedMessage = "value must be an integer greater than zero., received: ##-Inf",
            portedMessage = "value must be an integer greater than zero., received: \"-Infinity\"",
        ),
        DeviationCase(
            label = "a non-finite body at the ROOT, the same seam one level out (QA Issue 1 / PARITY 10.14)",
            body = "1e400",
            // The EMPTY path, which is the assertion as much as the message is: at the root
            // `specific-errors` is itself the one-element array of messages, so `specificError` reaches
            // its leaf without descending. A leg that answered the by-path map instead would fail here
            // on the shape before the message was ever compared.
            path = emptyList(),
            // The SAME seam as the two `item_id` rows above, one nesting level out, and it survives the
            // root fix for the same reason: the retained handler is given the parsed `Double` infinity
            // and `pr-str` spells it `##Inf`, while compat re-encodes that value with the host's own
            // Cheshire, which writes a non-finite `Double` as the JSON STRING `"Infinity"`. So the
            // module is handed `"Infinity"` -- a body byte-identical to one from a client that sent that
            // string -- and renders it as the string it is. Nothing in the module can tell the two
            // apart, which is why this is pinned rather than closed. Both values were measured: the
            // retained one on a running instance with `-Dmb.bookmarks.impl=clojure`, the ported one by
            // this case.
            retainedMessage = "invalid type, received: ##Inf",
            portedMessage = "invalid type, received: \"Infinity\"",
        ),
        DeviationCase(
            label = "a form-encoded body with NO `orderings` field -- the control, identical on both legs",
            body = "zzz=1",
            contentType = FORM_CONTENT_TYPE,
            path = listOf("orderings"),
            // Both messages are the same deliberately: this row asserts that the media type alone does
            // NOT divide the two legs. What divides them is `wrap-params` finding an `orderings` field
            // to hand over, so a form body that carries no such field agrees exactly -- which is what
            // bounds the deviation above to the two rows that precede this one.
            retainedMessage = "missing required key, received: nil",
            portedMessage = "missing required key, received: nil",
        ),
    )

    private class DeviationCase(
        val label: String,
        val body: String,
        /** Path into `specific-errors`; a numeric segment indexes an array. */
        val path: List<String>,
        val retainedMessage: String,
        val portedMessage: String,
        /** The request media type. Defaults to JSON, which is what every case but the form one sends. */
        val contentType: String = JSON_CONTENT_TYPE,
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

    // ==============================================================================================
    // Region 16 -- the wire contract: `Accept`, request `Content-Type`, and the 204's `Content-Type`
    //
    // Three properties of the envelope rather than of the payload, and each one was a QA finding
    // whose whole content is a comparison between the two legs -- which makes this class, not a unit
    // test, the instrument for all three.
    //
    //  - `Accept` (F4-1): the retained stack never reads it, and Boot's default manager did.
    //  - request `Content-Type` (F4-2): the retained stack parses the body only when the header
    //    matches `^application/(.+?\+)?json`, and Spring refused anything else outright.
    //  - the 204's `Content-Type` (F4-5): both legs carry one, added ABOVE the route map, and the
    //    measurement below is what keeps that agreement honest rather than assumed.
    // ==============================================================================================

    /**
     * Every operation, under every `Accept` value: one answer, and the same one on both legs.
     *
     * ## What is being measured
     *
     * The retained stack decides a response's media type from the response. `wrap-streamed-json-response*`
     * serializes a collection body and labels it `application/json; charset=utf-8`
     * (`src/metabase/server/middleware/json.clj:56-68`); `add-content-type*` labels anything that
     * arrives unlabelled (`src/metabase/server/middleware/misc.clj:36-41`). Neither reads the request's
     * `Accept` header, and nothing between the Jetty adapter and `src/metabase/bookmarks/api.clj:37-87`
     * does either. So `Accept` is not a weak signal in the retained implementation, it is an ignored
     * one, and the ported leg has to ignore it just as completely.
     *
     * ## The failure this closes
     *
     * QA F4-1. With no `configureContentNegotiation` override, `WebMvcAutoConfiguration` gave the
     * module a `HeaderContentNegotiationStrategy`, and the four handler methods declare no `produces`.
     * `Accept: text/plain` and `Accept: application/xml` therefore left
     * `AbstractMessageConverterMethodProcessor` with no compatible converter and it raised
     * `HttpMediaTypeNotAcceptableException`: a **406**, with a Spring-authored `text/plain` body and an
     * `Accept` RESPONSE header the retained stack never sets.
     *
     * On `POST` that is a correctness bug and not a formatting one, because the exception is raised on
     * the way OUT -- after the handler returned and the insert committed. The caller was told a
     * successful create had failed, and a caller that retried on 406 then met the duplicate-create
     * 400, so no sequence of responses would ever have told it the truth. That is why the `POST` case
     * below asserts the row state as well as the response: a 406 whose row was rolled back would be a
     * different, smaller bug than the one that was measured.
     *
     * ## Why four values
     *
     * A concrete type no Jackson converter can write, a concrete type nothing in this context writes,
     * the wildcard, and the type the module actually emits. The first two reproduce the finding; the
     * last two are the controls that show negotiation was fixed rather than disabled into a different
     * wrong answer. Each is sent as a real lower-cased HTTP header, because that is the only channel
     * the mounted handler has -- `build-mock-request`'s `:accept` key is read by
     * `test/metabase/test/http_client.clj` alone and never reaches either leg.
     *
     * The comparison is the ordinary [compare], so the `Accept` RESPONSE header is inside it too: it
     * is on [allowListedHeaders] precisely so a 406's fingerprint cannot slip past on one leg.
     */
    @TestFactory
    @DisplayName("The Accept header changes nothing: all four operations x four Accept values, both legs")
    fun theAcceptHeaderIsIgnoredByEveryOperation(): List<DynamicNode> =
        ACCEPT_VALUES.flatMap { accept ->
            listOf(
                DynamicTest.dynamicTest("GET under `Accept: $accept`") {
                    val specs = listOf(FixtureSpec(kind = "card", name = "accept card $accept", createdAtOffset = 10))
                    val normalized = Leg.entries.map { leg ->
                        withListFixture(specs) { fixture ->
                            val capture = dispatch(leg, request("get", URI_ROOT, rastaToken, accept = accept))
                            assertEquals(
                                OK,
                                capture.status,
                                "${leg.label}: `Accept: $accept` must not change the status of a list that " +
                                    "the retained stack answers 200 regardless of what was asked for. It " +
                                    "answered ${capture.status} with ${render(capture.text)}.",
                            )
                            assertEquals(
                                listOf("accept card $accept"),
                                (capture.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] },
                                "${leg.label}: `Accept: $accept` must not change the body either.",
                            )
                            normalizeList(capture, fixture)
                        }
                    }
                    compare("GET $URI_ROOT (Accept: $accept)", OK, normalized[0], normalized[1])
                },
                DynamicTest.dynamicTest("POST under `Accept: $accept`") {
                    val normalized = Leg.entries.map { leg ->
                        withTargetFixture("card", "collection-read-granted") { targetId ->
                            val capture = dispatch(
                                leg,
                                request("post", targetUri("card", targetId), rastaToken, accept = accept),
                            )
                            assertEquals(
                                OK,
                                capture.status,
                                "${leg.label}: `Accept: $accept` on POST must answer 200. It answered " +
                                    "${capture.status} with ${render(capture.text)}. A 406 here is raised " +
                                    "AFTER the insert has committed, so the caller is told a successful " +
                                    "create failed and no later response corrects it.",
                            )
                            assertEquals(
                                setOf("id", "user_id", ITEM_ID_COLUMNS.getValue("card"), "created_at"),
                                asJsonObject(capture.body, "${leg.label} POST body").keys,
                                "${leg.label}: the raw inserted row's key set is part of the contract and " +
                                    "cannot depend on `Accept`.",
                            )
                            // The row state, asserted per leg and relationally to its own fixture,
                            // because the two fixtures disagree about every generated id (AAP 0.10.2).
                            // This is what makes the case measure the FULL finding: the 406 it closes
                            // came with a committed row, so a response fix that also lost the row would
                            // satisfy a status-only assertion while breaking the create.
                            val listed = dispatch(leg, request("get", URI_ROOT, rastaToken))
                            val rows = (listed.body as List<*>).map { asJsonObject(it, "${leg.label} row") }
                            assertEquals(
                                listOf("card-$targetId"),
                                rows.map { it["id"] },
                                "${leg.label}: after a POST under `Accept: $accept` the caller must own " +
                                    "exactly the one bookmark just created -- no row lost, and none " +
                                    "written twice.",
                            )
                            normalizePostRow(capture, "card", targetId, 0)
                        }
                    }
                    compare("POST ${targetUri("card", ":id")} (Accept: $accept)", OK, normalized[0], normalized[1])
                },
                DynamicTest.dynamicTest("DELETE under `Accept: $accept`") {
                    val specs = listOf(FixtureSpec(kind = "card", name = "accept delete $accept", createdAtOffset = 10))
                    val normalized = Leg.entries.map { leg ->
                        withListFixture(specs) { fixture ->
                            val itemId = fixture.items.single().itemId
                            val capture = dispatch(
                                leg,
                                request("delete", targetUri("card", itemId), rastaToken, accept = accept),
                            )
                            assertEquals(
                                NO_CONTENT,
                                capture.status,
                                "${leg.label}: `Accept: $accept` must not change the delete's 204.",
                            )
                            assertEquals(null, capture.text, "${leg.label}: a 204 carries no body at all.")
                            exact(capture)
                        }
                    }
                    compare(
                        "DELETE ${targetUri("card", ":id")} (Accept: $accept)",
                        NO_CONTENT,
                        normalized[0],
                        normalized[1],
                    )
                },
                DynamicTest.dynamicTest("PUT /ordering under `Accept: $accept`") {
                    val normalized = Leg.entries.map { leg ->
                        withListFixture(emptyList()) {
                            val capture = dispatch(
                                leg,
                                request("put", URI_ORDERING, rastaToken, """{"orderings":[]}""", accept = accept),
                            )
                            assertEquals(
                                NO_CONTENT,
                                capture.status,
                                "${leg.label}: `Accept: $accept` must not change the reorder's 204.",
                            )
                            assertEquals(null, capture.text, "${leg.label}: a 204 carries no body at all.")
                            exact(capture)
                        }
                    }
                    compare("PUT $URI_ORDERING (Accept: $accept)", NO_CONTENT, normalized[0], normalized[1])
                },
            )
        }

    /**
     * A request media type the retained rule refuses is answered by the SCHEMA, identically on both
     * legs, and writes nothing.
     *
     * ## The retained chain, in three steps
     *
     *  1. `parse-json-or-exc` decodes the entity into `:body` only when there IS one and the raw
     *     `content-type` matches `^application/(.+?\+)?json`
     *     (`src/metabase/server/middleware/json.clj:93-103`).
     *  2. `request-body` then takes `:form-params` if any, else `:body` -- but discards a `:body` that
     *     is still a Jetty `HttpInput`, i.e. anything step 1 did not decode
     *     (`src/metabase/api/macros.clj:607-612`).
     *  3. `decode-and-validate-params` validates `(or params {})` (`:405`).
     *
     * So a refused media type never produces a media-type error on the retained leg: the endpoint is
     * entered having seen no body, and the frozen schema answers the same 400 it answers for `{}`.
     * Spring answered **415** before the handler was reached, with an `Accept` response header (QA
     * F4-2), which is what `servlet/HostServletRequest.effectiveContentType` closes.
     *
     * ## Why these requests are bodiless
     *
     * Step 2 is the reason, and it is a property of PRODUCTION that this harness cannot reproduce: the
     * `HttpInput` test only holds for an entity Jetty read off a socket, and a mock request's `:body`
     * is a `ByteArrayInputStream`. So a body-present refused request would take a path here -- the
     * undecoded stream reaching the validator AS the parameter map -- that no real request ever takes,
     * and the retained leg would answer something production never answers.
     *
     * A bodiless request reaches the identical state by the other branch of step 2 (`(:body request)`
     * is nil), so it measures the same contract without depending on the container. The body-present
     * case is measured separately by [aBodyPresentRefusedMediaTypeMatchesTheRetainedRefusal], against
     * the retained leg's answer for the state production would have put it in.
     *
     * ## What is asserted beyond the response
     *
     * Each leg lists its bookmarks before and after, so "writes nothing" is measured rather than
     * assumed: an ordering row written by a refused request would reorder the list, and a `PUT` that
     * reached `save-ordering!` at all would have deleted the caller's existing rows first. The
     * cross-leg listing comparison catches a divergence on one leg only; the per-leg before/after
     * assertion catches both legs writing.
     */
    @TestFactory
    @DisplayName("A refused request media type is answered by the schema, identically, and writes nothing")
    fun aRefusedRequestMediaTypeIsAnsweredByTheSchema(): List<DynamicNode> =
        refusedMediaTypeCases.map { (label, contentType) ->
            DynamicTest.dynamicTest(label) {
                val specs = listOf(
                    FixtureSpec(kind = "card", name = "refused card", createdAtOffset = 10),
                    FixtureSpec(kind = "dashboard", name = "refused dashboard", createdAtOffset = 20),
                )
                val refusals = mutableListOf<Normalized>()
                val listings = mutableListOf<Normalized>()
                Leg.entries.forEach { leg ->
                    withListFixture(specs) { fixture ->
                        val before = dispatch(leg, request("get", URI_ROOT, rastaToken))
                        val order = (before.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] }

                        val capture = dispatch(
                            leg,
                            request("put", URI_ORDERING, rastaToken, json = null, contentType = contentType),
                        )
                        assertEquals(
                            BAD_REQUEST,
                            capture.status,
                            "${leg.label}: $label must answer 400 -- the schema's answer for an empty " +
                                "parameter map -- and not a media-type refusal. It answered " +
                                "${capture.status} with ${render(capture.text)}.",
                        )
                        assertEquals(
                            MISSING_ORDERINGS_MESSAGE,
                            specificError(capture, listOf("orderings")),
                            "${leg.label}: $label must be reported as an ABSENT `orderings` key, because " +
                                "that is exactly what the retained endpoint is handed.",
                        )
                        refusals += exact(capture)

                        val after = dispatch(leg, request("get", URI_ROOT, rastaToken))
                        assertEquals(
                            order,
                            (after.body as List<*>).map { asJsonObject(it, "${leg.label} row")["name"] },
                            "${leg.label}: $label must write nothing. The list order changed, which means " +
                                "an ordering row was written or deleted by a request that was refused.",
                        )
                        listings += normalizeList(after, fixture)
                    }
                }
                compare("PUT $URI_ORDERING ($label)", BAD_REQUEST, refusals[0], refusals[1])
                compare("GET $URI_ROOT after $label", OK, listings[0], listings[1])
            }
        }

    /**
     * The body-present half of the same rule: the ported leg's answer to a refused media type CARRYING
     * an entity equals the retained leg's answer to the state production would have left it in.
     *
     * ## Why the two legs are sent different requests, and why that is still a measurement
     *
     * This is the one comparison in this file where the two legs are not handed the identical Ring
     * map, so the reasoning is set out rather than assumed. In production a refused entity is a Jetty
     * `HttpInput`, `request-body` discards it (`src/metabase/api/macros.clj:611`), and the endpoint is
     * entered with `{}` -- provably the same state a bodiless request produces, by the other branch of
     * the same `or`. This harness cannot build an `HttpInput`: it needs a live `HttpChannel`, and a
     * mock request's `:body` is a `ByteArrayInputStream`, which `request-body` would hand to the
     * validator AS the parameter map. So the retained leg is sent the request that reproduces
     * production's STATE, and the ported leg the request production actually receives.
     *
     * The alternative -- sending both legs the body and comparing -- would compare the ported leg
     * against a retained behaviour that exists only in this harness, which is worse than useless: it
     * would fail on a correct port and pass on a broken one. Omitting the case would leave the half of
     * F4-2 that QA actually reproduced unmeasured.
     */
    @TestFactory
    @DisplayName("A refused media type carrying a body matches the retained refusal for the same state")
    fun aBodyPresentRefusedMediaTypeMatchesTheRetainedRefusal(): List<DynamicNode> =
        refusedMediaTypeCases.map { (label, contentType) ->
            DynamicTest.dynamicTest("$label, carrying a body") {
                val normalized = Leg.entries.map { leg ->
                    withListFixture(emptyList()) {
                        // RETAINED: bodiless, which is the state `request-body` leaves production in.
                        // PORTED: the request as sent, entity included.
                        val json = if (leg == Leg.RETAINED) null else VALID_ORDERING_BODY
                        val capture = dispatch(
                            leg,
                            request("put", URI_ORDERING, rastaToken, json = json, contentType = contentType),
                        )
                        assertEquals(
                            BAD_REQUEST,
                            capture.status,
                            "${leg.label}: $label with a body must answer 400, not 415. It answered " +
                                "${capture.status} with ${render(capture.text)}.",
                        )
                        exact(capture)
                    }
                }
                compare("PUT $URI_ORDERING ($label, with a body)", BAD_REQUEST, normalized[0], normalized[1])
            }
        }

    /**
     * Every media type the retained regex ADMITS still decodes the body, on both legs.
     *
     * The controls for the factories above, and one of them is a genuine boundary rather than a
     * variation: `application/jsonx`. `parse-json-or-exc`'s regex is anchored only at its start, so the
     * retained leg decodes that body -- while Spring's Jackson converter reads `application/json` and
     * the wildcard `+json` family and nothing else. Presenting an admitted type verbatim would
     * therefore have answered 415 for a body the retained leg accepts, which is why
     * `effectiveContentType` canonicalizes the media-type token and keeps only the parameters. This
     * row is what measures that; without it the canonicalization would be an untested claim.
     */
    @TestFactory
    @DisplayName("Every media type the retained regex admits still decodes the body, on both legs")
    fun anAdmittedRequestMediaTypeStillDecodesTheBody(): List<DynamicNode> =
        (
            JSON_CONTENT_TYPES.map { "an admitted media type ($it)" to it } +
                listOf("an unanchored suffix the retained regex admits (application/jsonx)" to "application/jsonx")
            ).map { (label, contentType) ->
            DynamicTest.dynamicTest(label) {
                val specs = listOf(FixtureSpec(kind = "card", name = "admitted card", createdAtOffset = 10))
                val puts = mutableListOf<Normalized>()
                val listings = mutableListOf<Normalized>()
                Leg.entries.forEach { leg ->
                    withListFixture(specs) { fixture ->
                        val itemId = fixture.items.single().itemId
                        val capture = dispatch(
                            leg,
                            request(
                                "put",
                                URI_ORDERING,
                                rastaToken,
                                json = orderingBody(listOf("card" to itemId)),
                                contentType = contentType,
                            ),
                        )
                        assertEquals(
                            NO_CONTENT,
                            capture.status,
                            "${leg.label}: $label must still be decoded and answered 204. It answered " +
                                "${capture.status} with ${render(capture.text)}.",
                        )
                        puts += exact(capture)
                        // The ordering the body carried is asserted through the list, so "decoded" means
                        // the value reached the database rather than merely that nothing complained.
                        val listed = dispatch(leg, request("get", URI_ROOT, rastaToken))
                        assertEquals(
                            listOf("card-$itemId"),
                            (listed.body as List<*>).map { asJsonObject(it, "${leg.label} row")["id"] },
                            "${leg.label}: $label -- the decoded ordering must be the one that was sent.",
                        )
                        listings += normalizeList(listed, fixture)
                    }
                }
                compare("PUT $URI_ORDERING ($label)", NO_CONTENT, puts[0], puts[1])
                compare("GET $URI_ROOT after $label", OK, listings[0], listings[1])
            }
        }

    /**
     * Every null-bodied 204 carries the SAME `Content-Type` on both legs, and no body bytes.
     *
     * ## Why this is a measurement and not a fix
     *
     * QA F4-5 expected a 204 to carry no `Content-Type` at all. Both legs carry one --
     * `application/json;charset=utf-8` -- and it is added ABOVE the route map: `add-content-type*`
     * puts it on every `/api/` and `/auth/` response that lacks one, 204s included
     * (`src/metabase/server/middleware/misc.clj:36-41`). The module contributes nothing to it;
     * `web/BookmarkResponses.noContent` sets no media type, and the same header appears on
     * `DELETE /api/session`, which has no Kotlin involvement whatsoever.
     *
     * Removing it would mean editing that middleware, which is outside the AAP §0.3.1 ten-file
     * allow-list and would change every 204 in the product -- the AAP §0.9.2 MUST-NOT "no change to
     * any endpoint outside `/api/bookmark`". So the finding is closed as *already at parity*, and this
     * case is what keeps that true: it asserts the two legs agree, rather than asserting a value,
     * because the value belongs to the retained middleware and may legitimately change there. A
     * module-level change that started or stopped setting the header would fail here.
     *
     * All four bookmark 204s are covered, because they arrive by two different routes -- the delete
     * returns from the service whether or not a row matched, and the reorder returns after writing --
     * and a header set on one path only would otherwise be invisible.
     */
    @TestFactory
    @DisplayName("Every 204 carries the same Content-Type on both legs, and no body (QA F4-5)")
    fun theNoContentResponsesAgreeOnTheirContentType(): List<DynamicNode> =
        listOf(
            "DELETE of an existing bookmark" to true,
            "DELETE of a bookmark that does not exist" to false,
        ).map { (label, seeded) ->
            DynamicTest.dynamicTest(label) {
                val specs = if (seeded) {
                    listOf(FixtureSpec(kind = "card", name = "204 card", createdAtOffset = 10))
                } else {
                    emptyList()
                }
                val contentTypes = Leg.entries.map { leg ->
                    withListFixture(specs) { fixture ->
                        val itemId = fixture.items.singleOrNull()?.itemId ?: ABSENT_ITEM_ID
                        val capture = dispatch(leg, request("delete", targetUri("card", itemId), rastaToken))
                        assertEquals(NO_CONTENT, capture.status, "${leg.label}: $label answers 204.")
                        assertEquals(null, capture.text, "${leg.label}: $label carries no body bytes.")
                        capture.headers[CONTENT_TYPE_HEADER]
                    }
                }
                assertEquals(
                    contentTypes[0],
                    contentTypes[1],
                    "$label: the two legs disagree about the 204's `Content-Type`. Whatever the value " +
                        "is, it comes from `src/metabase/server/middleware/misc.clj:36-41` and must " +
                        "reach both legs identically; a difference means the module started or stopped " +
                        "setting one of its own.",
                )
                assertNotNull(
                    contentTypes[0],
                    "$label: neither leg carried a `Content-Type` on its 204. That is what QA F4-5 " +
                        "expected to see and what neither implementation does -- `add-content-type*` " +
                        "labels every unlabelled `/api/` response -- so its absence means the RETAINED " +
                        "middleware changed and the PARITY.md 10.6 record needs revisiting, not that " +
                        "this module regressed.",
                )
            }
        } + listOf("[]", """[{"type":"card","item_id":1}]""").map { orderings ->
            DynamicTest.dynamicTest("PUT /ordering with $orderings") {
                val specs = listOf(FixtureSpec(kind = "card", name = "204 ordering card", createdAtOffset = 10))
                val contentTypes = Leg.entries.map { leg ->
                    withListFixture(specs) { fixture ->
                        val itemId = fixture.items.single().itemId
                        val body = if (orderings == "[]") {
                            """{"orderings":[]}"""
                        } else {
                            orderingBody(listOf("card" to itemId))
                        }
                        val capture = dispatch(leg, request("put", URI_ORDERING, rastaToken, body))
                        assertEquals(NO_CONTENT, capture.status, "${leg.label}: the reorder answers 204.")
                        assertEquals(null, capture.text, "${leg.label}: the reorder carries no body bytes.")
                        capture.headers[CONTENT_TYPE_HEADER]
                    }
                }
                assertEquals(
                    contentTypes[0],
                    contentTypes[1],
                    "PUT /ordering with $orderings: the two legs disagree about the 204's " +
                        "`Content-Type`. See the factory's note: the header is the retained " +
                        "middleware's, and only its EQUALITY across legs is this module's contract.",
                )
                assertNotNull(
                    contentTypes[0],
                    "PUT /ordering with $orderings: neither leg carried a `Content-Type` on its 204; " +
                        "see the sibling case for why that indicates a retained-middleware change " +
                        "rather than a module regression.",
                )
            }
        }

    /**
     * The media types the retained rule refuses, as data, shared by the two factories above.
     *
     * `null` means the header is omitted entirely. `Application/json` is here because
     * `parse-json-or-exc`'s regex carries no case-insensitive flag and is applied to the raw header,
     * so the retained leg does not decode it either -- a case-insensitive match in the port would
     * answer 204 where the retained leg answers 400. `application/x-www-form-urlencoded` is here
     * because it is the one refused type whose retained handling has a second path
     * (`wrap-params` populating `:form-params`), and a bodiless request is the form of it on which the
     * two legs provably agree; see PARITY.md 10.11 for the body-present form, which does not.
     */
    private val refusedMediaTypeCases: List<Pair<String, String?>> =
        NON_JSON_CONTENT_TYPES.map { contentType ->
            (contentType?.let { "a refused media type ($it)" } ?: "no media type at all") to contentType
        } + listOf(
            "a casing variant of the JSON media type (Application/json)" to "Application/json",
            "a form-encoded media type" to "application/x-www-form-urlencoded",
        )

    // Region 17 -- the route error boundary: the 500 contract (QA P6-1 and P7-1)
    //
    // Every scenario above measures a response the four endpoints CONTRACT for. This region measures
    // the one response they do not: an unhandled failure. QA measured two of them through the full
    // retained stack and found the same defect on both legs -- a 19,499-byte diagnostic body on the
    // ported leg (`Throwable->map`'s `trace`, `via` and `cause`, 203 frames, the table name, the
    // Exposed and PostgreSQL class names, the `jakarta.servlet` wrapper) and a 72,021-byte one on the
    // retained leg (the same, plus Toucan's `sql`, `args` and `uncompiled` and the `SQLException`
    // defmethod's `sql-exception-chain`) -- with nothing in the protected log but the generic
    // `middleware.log :: GET /api/bookmark 500` line, so an operator could not tell WHAT failed.
    //
    // `RingEntryPoint.errorBoundary` closes both. The retained middleware is untouched: it is the
    // error path of every endpoint in the product, and AAP 0.9.2 forbids changing behaviour outside
    // `/api/bookmark`. So the fix is route-scoped, which means this file -- the only harness that
    // composes the production stack around both legs -- is where it has to be measured.
    //
    // Each scenario asserts four things per leg and then compares the two legs:
    //   1. the status is 500 and the entity is exactly `{message, error_id}`;
    //   2. the entity discloses nothing on [FORBIDDEN_DISCLOSURES];
    //   3. the failure the IMPLEMENTATION raised -- recorded by the probe, inside the boundary -- DID
    //      disclose those things, so the sanitization is doing work rather than describing a failure
    //      that was harmless to begin with;
    //   4. exactly one ERROR record reached `metabase.compat.error-boundary`, carrying the throwable,
    //      the production implementation label, the failure stage and the SAME `error_id` the client
    //      was given -- and none of the request's secrets.
    // ==============================================================================================

    @Test
    @DisplayName("A real application-database failure: one sanitized 500 and one protected record, identically")
    fun aRealApplicationDatabaseFailureIsSanitizedIdenticallyOnBothLegs() {
        // Both dispatches happen while the table is parked; the assertions happen after it is back.
        // The captured log text and the captures outlive the rename, and no assertion helper below
        // touches the database, so nothing is measured against a half-restored schema.
        val observed = withCardBookmarkTableParked {
            Leg.entries.map { leg ->
                capturingBoundaryLog { dispatch(leg, request("get", URI_ROOT, rastaToken)) }
            }
        }
        val normalized = observed.map { (capture, log) ->
            assertTrue(
                capture.reachedLeaf,
                "${capture.leg.label}: the request must reach the implementation for the failure to be its own.",
            )
            assertSanitizedEntity(capture)
            assertTheFailureItselfWasDisclosing(capture)
            assertOneProtectedRecord(capture, log, MODULE_DISPATCH_STAGE, expectsThrowable = true)
            normalizeSanitizedError(capture)
        }
        compare("GET $URI_ROOT (application-database failure)", SERVER_ERROR, normalized[0], normalized[1])
    }

    @Test
    @DisplayName("Two differently disclosing failures produce one identical sanitized 500")
    fun twoDifferentlyDisclosingFailuresProduceTheSameSanitizedResponse() {
        val normalized = Leg.entries.map { leg ->
            // A leaf that fails on invocation, composed by the SAME `composeStack` the two live legs
            // use -- so the boundary, `+auth`, the route map and the whole middleware onion above it
            // are production's, and only the failure is injected.
            val stack = composeStack(FailingLeaf(injectedDisclosingFailure(leg)), leg)
            val (capture, log) = capturingBoundaryLog {
                dispatch(leg, stack, request("get", URI_ROOT, rastaToken))
            }
            assertTrue(capture.reachedLeaf, "${leg.label}: the injected failure must reach the boundary.")
            assertSanitizedEntity(capture)
            assertTheFailureItselfWasDisclosing(capture)
            assertOneProtectedRecord(capture, log, MODULE_DISPATCH_STAGE, expectsThrowable = true)
            normalizeSanitizedError(capture)
        }
        // The two injected throwables are deliberately DIFFERENT: an `ex-info` carrying Toucan's
        // `sql`/`args`/`uncompiled` over a `SQLException` cause on the retained leg, a plain
        // `RuntimeException` over the same cause on the ported one -- the two shapes QA measured. One
        // identical sanitized response out of two unrelated failures is the property that matters.
        compare("GET $URI_ROOT (injected disclosing failure)", SERVER_ERROR, normalized[0], normalized[1])
    }

    @Test
    @DisplayName("A 5xx the implementation RETURNS is sanitized too, keeps its status, and names its own stage")
    fun aServerErrorTheImplementationReturnsIsSanitizedOnBothLegs() {
        val normalized = Leg.entries.map { leg ->
            // A response rather than a throw: an implementation that answers 503 from a
            // `@RestControllerAdvice`, or a retained handler that returns a 500 map, discloses through
            // a different door and must be closed by the same boundary. The whole map is replaced, so
            // the `Content-Length` the fixture sets alongside the body cannot survive either.
            val stack = composeStack(RespondingLeaf(serverErrorResponse()), leg)
            val (capture, log) = capturingBoundaryLog {
                dispatch(leg, stack, request("get", URI_ROOT, rastaToken))
            }
            assertTrue(capture.reachedLeaf, "${leg.label}: the returned 5xx must reach the boundary.")
            assertSanitizedEntity(capture, expectedStatus = SERVICE_UNAVAILABLE)
            assertOneProtectedRecord(capture, log, MODULE_RESPONSE_STAGE, expectsThrowable = false)
            normalizeSanitizedError(capture)
        }
        compare("GET $URI_ROOT (implementation returned 503)", SERVICE_UNAVAILABLE, normalized[0], normalized[1])
    }

    // ----------------------------------------------------------------------------------------------
    // Region 17 -- the leaves, the failures, and the schema fault
    // ----------------------------------------------------------------------------------------------

    /** A mounted handler that fails on invocation, so the boundary's dispatch path is exercised. */
    private class FailingLeaf(private val failure: Throwable) : AFn() {
        override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? = throw failure
    }

    /** A mounted handler that ANSWERS -- with whatever it is given -- so the response path is exercised. */
    private class RespondingLeaf(private val response: Any?) : AFn() {
        override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? {
            val respondFn = respond as? IFn ?: fail("Ring passes a function as `respond`.")
            return respondFn.invoke(response)
        }
    }

    /**
     * A 503 Ring map with a header beside the body, as an implementation would return one.
     *
     * The extra header is the point: the boundary replaces the WHOLE map rather than assoc-ing a new
     * body into it, so a stale `Content-Length` -- or anything else the implementation set for an
     * entity that is no longer being sent -- cannot reach the client. The cross-leg header comparison
     * is what would catch it surviving.
     */
    private fun serverErrorResponse(): Any =
        applyFn.invoke(
            hashMapFn,
            listOf<Any?>(
                statusKey, 503L,
                headersKey, applyFn.invoke(hashMapFn, listOf<Any?>("content-length", "512")),
                bodyKey, LEAKY_SQL,
            ),
        ) ?: fail("`$CLOJURE_CORE_NS/$HASH_MAP_VAR` produced nil for the 503 fixture response.")

    /**
     * The disclosing throwable injected into [leg], in the shape QA measured on that leg.
     *
     * Retained: `ex-info` whose ex-data is Toucan's -- `:sql`, `:args`, `:uncompiled` -- over a
     * `java.sql.SQLException` cause, which is also what selects the retained `SQLException` defmethod
     * and its `sql-exception-chain` addition (`src/metabase/server/middleware/exceptions.clj:64-68`).
     * Ported: a plain `RuntimeException` over the same cause, which is what a Spring
     * `DispatcherServlet` produces once it has wrapped an Exposed failure and `RingTypes.dispatch` has
     * handed it to `raise`.
     *
     * Neither carries a `:status-code`, which is exactly why the retained middleware would fall to its
     * last branch and merge `Throwable->map` into the body. That is the defect; the boundary's
     * classification of "no status code" as a failure to sanitize is what closes it.
     */
    private fun injectedDisclosingFailure(leg: Leg): Throwable {
        val cause = java.sql.SQLException(LEAKY_MESSAGE)
        return when (leg) {
            Leg.RETAINED -> {
                val boundArguments = applyFn.invoke(
                    vectorFn,
                    List(LEAKY_BOUND_ARGUMENT_COUNT) { LEAKY_BOUND_ARGUMENT },
                )
                val data = applyFn.invoke(
                    hashMapFn,
                    listOf<Any?>(
                        sqlKey, LEAKY_SQL,
                        argsKey, boundArguments,
                        uncompiledKey, LEAKY_UNCOMPILED,
                    ),
                )
                exInfoFn.invoke(LEAKY_MESSAGE, data, cause) as? Throwable
                    ?: fail("`$CLOJURE_CORE_NS/$EX_INFO_VAR` did not produce a Throwable.")
            }
            Leg.PORTED -> RuntimeException("Request processing failed: $LEAKY_MESSAGE", cause)
        }
    }

    /**
     * Rename `card_bookmark` away, run [body], and put it back on every exit path.
     *
     * This is the closest reachable analogue of the QA reproduction, which revoked `SELECT` on the
     * table: both list implementations read it as one branch of a five-branch `UNION ALL`, so with the
     * table gone both fail inside the database driver rather than at an injection point of this
     * harness's choosing. That distinction is the whole reason the scenario exists -- an injected
     * throwable proves the boundary classifies what it is handed, and only a real fault proves the
     * failure a live query produces is a failure the boundary is handed at all.
     *
     * Three properties are deliberate:
     *
     *  - No fixture is open. DDL commits implicitly on MySQL, which would end a fixture's rollback-only
     *    transaction, and [assertingNothingCommitted] reads `card_bookmark` -- so a fixture here would
     *    either corrupt the measurement or fail on the parked table rather than on the assertion.
     *  - The restore runs whether the body returned or threw, and a restore failure is either raised on
     *    its own or attached as a suppressed cause to the body's -- because a parked table would fail
     *    every later bookmark test in this JVM, and the diagnosis must not be lost behind them.
     *  - The rename happens BEFORE the `try`, so a rename that never succeeded is not followed by a
     *    restore of a table that was never parked.
     */
    private fun <T> withCardBookmarkTableParked(body: () -> T): T {
        executeDdl("ALTER TABLE $FAILING_TABLE RENAME TO $PARKED_TABLE", "parking $FAILING_TABLE")
        val outcome = runCatching(body)
        val restored = runCatching {
            executeDdl("ALTER TABLE $PARKED_TABLE RENAME TO $FAILING_TABLE", "restoring $FAILING_TABLE")
        }
        outcome.exceptionOrNull()?.let { bodyFailure ->
            restored.exceptionOrNull()?.let(bodyFailure::addSuppressed)
            throw bodyFailure
        }
        restored.getOrThrow()
        return outcome.getOrThrow()
    }

    /**
     * Execute one DDL statement against the application database.
     *
     * `next.jdbc/execute!` over `{:datasource (mdb/app-db)}` is how the retained suite issues raw DDL
     * (`test/metabase/testing_api/api_test.clj:91-94`), and `app-db` is the `ApplicationDB` record
     * itself -- a `javax.sql.DataSource` -- so the statement lands on whichever engine the run is
     * configured for without this file naming one.
     */
    private fun executeDdl(sql: String, what: String) {
        val spec = applyFn.invoke(hashMapFn, listOf<Any?>(datasourceKey, appDbFn.invoke()))
        try {
            executeFn.invoke(spec, vectorFn.invoke(sql))
        } catch (failure: Throwable) {
            throw IllegalStateException("Failed while $what with: $sql", failure)
        }
    }

    // ----------------------------------------------------------------------------------------------
    // Region 17 -- the assertions
    // ----------------------------------------------------------------------------------------------

    /**
     * P6-1: the response's entity is exactly `{message, error_id}` and discloses nothing.
     *
     * @param expectedStatus 500 for an unhandled failure -- the boundary's own default, since a
     *   throwable with no `:status-code` names none -- and the implementation's own status where it
     *   returned one, which the boundary preserves.
     */
    private fun assertSanitizedEntity(capture: Capture, expectedStatus: Long = SERVER_ERROR) {
        assertEquals(
            expectedStatus,
            capture.status,
            "${capture.leg.label}: the sanitized response must answer $expectedStatus. " +
                "Body: ${render(capture.body)}",
        )
        val body = asJsonObject(capture.body, "${capture.leg.label} sanitized entity")
        assertEquals(
            setOf(MESSAGE_KEY, ERROR_ID_KEY),
            body.keys,
            "${capture.leg.label}: the sanitized entity must carry exactly `$MESSAGE_KEY` and `$ERROR_ID_KEY`. " +
                "Any other key is a channel the failure can travel down, which is what P6-1 measured.",
        )
        assertEquals(
            SANITIZED_MESSAGE_TEXT,
            body[MESSAGE_KEY],
            "${capture.leg.label}: the message must be the retained generic text.",
        )
        val errorId = body[ERROR_ID_KEY] as? String
            ?: fail("${capture.leg.label}: `$ERROR_ID_KEY` is ${render(body[ERROR_ID_KEY])} rather than a string.")
        java.util.UUID.fromString(errorId)
        val text = capture.text
            ?: fail("${capture.leg.label}: the sanitized response carries no entity at all.")
        assertTrue(
            text.length <= MAX_SANITIZED_BODY_LENGTH,
            "${capture.leg.label}: the sanitized entity is ${text.length} bytes. QA measured 19,499 and 72,021; " +
                "anything of that order means a diagnostic is still being written. Body: ${render(text)}",
        )
        FORBIDDEN_DISCLOSURES.forEach { forbidden ->
            assertTrue(
                !text.contains(forbidden, ignoreCase = true),
                "${capture.leg.label}: the sanitized entity discloses '$forbidden'. Body: ${render(text)}",
            )
        }
    }

    /**
     * The non-vacuity half of P6-1: what the implementation raised DID disclose what the client no
     * longer sees.
     *
     * Read off the probe's recording -- which sits inside the boundary -- and rendered the way the
     * retained middleware's last branch renders it, `Throwable->map` merged with the ex-data
     * (`src/metabase/server/middleware/exceptions.clj:52-56`). Without this assertion a boundary that
     * had accidentally been handed a harmless failure would produce an identically clean body and the
     * scenario would pass having measured nothing.
     */
    private fun assertTheFailureItselfWasDisclosing(capture: Capture) {
        val failure = capture.innerFailure
            ?: fail(
                "${capture.leg.label}: the implementation raised nothing, so there is no disclosure for the " +
                    "boundary to have withheld and this scenario would pass vacuously.",
            )
        val asRetainedWouldRenderIt =
            "${prStrFn.invoke(throwableToMapFn.invoke(failure))} ${prStrFn.invoke(exDataFn.invoke(failure))}"
        assertTrue(
            asRetainedWouldRenderIt.contains(FAILING_TABLE, ignoreCase = true),
            "${capture.leg.label}: the raised failure does not name `$FAILING_TABLE`, so it is not the disclosing " +
                "failure this scenario is about: ${render(asRetainedWouldRenderIt)}",
        )
        assertTrue(
            asRetainedWouldRenderIt.contains("trace", ignoreCase = true),
            "${capture.leg.label}: the raised failure carries no stack trace, so the body the retained middleware " +
                "would have merged is not the body P6-1 measured: ${render(asRetainedWouldRenderIt)}",
        )
    }

    /**
     * P7-1: exactly one ERROR record, at the boundary's logger, joinable to the client's `error_id`.
     *
     * @param log everything the boundary's logger emitted while the dispatch ran, as the installed
     *   appender formatted it.
     * @param expectedStage `module-dispatch` for a raise or a throw, `module-response` for a 5xx the
     *   implementation returned. Asserted because the two are different faults with different
     *   remedies, and a record that named the wrong one would send an operator to the wrong place.
     * @param expectsThrowable whether a throwable must be attached. True for a dispatch failure, where
     *   withholding the trace from the client is the whole point of putting it here instead; false for
     *   a returned 5xx, where there IS no throwable and a record that rendered one would be inventing
     *   it.
     */
    private fun assertOneProtectedRecord(
        capture: Capture,
        log: String,
        expectedStage: String,
        expectsThrowable: Boolean,
    ) {
        val leg = capture.leg.label
        val errorId = asJsonObject(capture.body, "$leg sanitized entity")[ERROR_ID_KEY] as String
        assertTrue(
            log.isNotBlank(),
            "$leg: the boundary's logger emitted nothing for a failure the client was answered generically for. " +
                "P7-1 is precisely that state: the throwable's only remaining destination would be nowhere. " +
                loggingDiagnostics(),
        )
        val occurrences = Regex(Regex.escape("error_id=$errorId")).findAll(log).count()
        assertEquals(
            1,
            occurrences,
            "$leg: one failure must produce exactly one record naming its error_id. Found $occurrences in:\n$log",
        )
        listOf(
            "ERROR",
            ERROR_BOUNDARY_LOGGER,
            "stage=$expectedStage",
            "implementation=${capture.leg.implementation}",
            "route-prefix=$PREFIX",
            // Upper case because that is the form `RingTypes.requestMethod` normalizes to for the module
            // SPI (`HostRequest.method` is documented as `GET | POST | PUT | DELETE`), so the record
            // carries the value the module was handed rather than a second rendering of it.
            "method=GET",
            "uri=$URI_ROOT",
            "operation=/",
            "error_id=$errorId",
        ).forEach { field ->
            assertTrue(
                log.contains(field),
                "$leg: the record does not name `$field`, which P7-1 requires in order to identify the route, " +
                    "operation, implementation, failure stage and severity. Record:\n$log",
            )
        }
        listOf(SESSION_HEADER, rastaToken).forEach { secret ->
            assertTrue(
                !log.contains(secret, ignoreCase = true),
                "$leg: the record carries '$secret'. A protected log is still not a place for a session key. " +
                    "Record:\n$log",
            )
        }
        if (expectsThrowable) {
            assertTrue(
                log.contains(FAILING_TABLE, ignoreCase = true),
                "$leg: the record does not carry the original throwable -- nothing in it names `$FAILING_TABLE`, " +
                    "which only the failure itself can supply, since the message the boundary builds deliberately " +
                    "does not. P7-1's whole point is that the trace reaches the protected log even though the " +
                    "client no longer sees it. Record:\n$log",
            )
            assertTrue(
                STACK_TRACE_MARKERS.any { marker -> log.contains(marker) },
                "$leg: the record carries no rendered stack trace: $STACK_TRACE_MARKERS are both absent. Record:" +
                    "\n$log",
            )
        } else {
            STACK_TRACE_MARKERS.forEach { marker ->
                assertTrue(
                    !log.contains(marker),
                    "$leg: a 5xx the implementation RETURNED has no throwable, so the record must not render one, " +
                        "and '$marker' says it did. Record:\n$log",
                )
            }
        }
    }

    /**
     * The sanitized response with its `error_id` replaced by a token.
     *
     * The identifier is asserted to be a UUID and asserted to be the one the protected record carries
     * before it gets here, so nothing about it is discarded unchecked -- what is dropped is only the
     * cross-leg comparison of two values that are fresh per failure by design.
     */
    private fun normalizeSanitizedError(capture: Capture): Normalized {
        val body = asJsonObject(capture.body, "${capture.leg.label} sanitized entity")
        return Normalized(
            leg = capture.leg,
            declined = capture.declined,
            reachedLeaf = capture.reachedLeaf,
            status = capture.status,
            headers = allowListedHeaders(capture),
            bodyKind = capture.bodyKind,
            body = body + (ERROR_ID_KEY to ERROR_ID_TOKEN),
            createdAt = null,
        )
    }

    /**
     * Run [body] with a real Log4j 2 appender installed on the boundary's logger, and return both its
     * result and everything that logger emitted.
     *
     * `metabase.logger.core/for-ns` creates a `LoggerConfig` named exactly
     * `metabase.compat.error-boundary`, attaches an `OutputStreamAppender` over [sink] carrying the
     * layout of the nearest ancestor appender, and hands back an `AutoCloseable` that removes both
     * again (`src/metabase/logger/core.clj:148-170`). Three properties are why this, and not the ring
     * buffer `/api/logger/logs` serves:
     *
     *  - It is the real Log4j 2 path, not a stub. The boundary emits through
     *    `clojure.tools.logging/log*` exactly as it does in production, the host's configured factory
     *    routes the event, and what is asserted below is a formatted log record.
     *  - It is scoped to one logger, so "exactly one record" is a count of what THIS failure produced
     *    rather than a count against a fan-out that depends on how many `LoggerConfig`s happen to
     *    carry the host's shared appender.
     *  - It is immune to the reconfiguration recorded on [LOGGER_CORE_NS] above, which leaves the
     *    shared buffer permanently detached mid-run.
     *
     * The appender is removed in a `finally`, so a failing body cannot leave a `LoggerConfig` behind
     * for the next test to inherit.
     */
    private fun <T> capturingBoundaryLog(body: () -> T): Pair<T, String> {
        ClojureRuntime.require(LOGGER_CORE_NS)
        val sink = java.io.ByteArrayOutputStream()
        val handle = forNsFn.invoke(sink, ERROR_BOUNDARY_LOGGER) as? AutoCloseable
            ?: fail(
                "`$LOGGER_CORE_NS/$FOR_NS_VAR` did not return an AutoCloseable, so the appender could not be " +
                    "installed and no record could be read. ${loggingDiagnostics()}",
            )
        val result = try {
            body()
        } finally {
            handle.close()
        }
        return result to String(sink.toByteArray(), StandardCharsets.UTF_8)
    }

    /**
     * Why an emission did not arrive, in the terms a reader would otherwise have to reconstruct.
     *
     * Assembled only on failure, and reflectively, because `log4j-core` is on this module's test
     * RUNTIME classpath but deliberately not on its compile classpath -- so the `LoggerConfig` that
     * governs the boundary's logger can be interrogated but not imported. Two facts settle the question
     * between them: which factory `clojure.tools.logging` selected, and which `LoggerConfig` the logger
     * name resolves to, with which level, appenders and additivity.
     */
    private fun loggingDiagnostics(): String {
        val factory = ClojureRuntime.deref(TOOLS_LOGGING_NS, LOGGER_FACTORY_VAR)
        val factoryName = runCatching {
            ClojureRuntime.fn(TOOLS_LOGGING_IMPL_NS, "name").invoke(factory)
        }.getOrElse { failure -> "unreadable (${failure.javaClass.name})" }
        val loggerConfig = runCatching { effectiveNsLoggerFn.invoke(ERROR_BOUNDARY_LOGGER) }.getOrNull()
        val configDescription = if (loggerConfig == null) {
            "no LoggerConfig resolved"
        } else {
            listOf("getName", "getLevel", "getAppenders", "isAdditive").joinToString(", ") { accessor ->
                val value = runCatching {
                    loggerConfig.javaClass.getMethod(accessor).invoke(loggerConfig)
                }.getOrElse { failure -> "unreadable (${failure.javaClass.name})" }
                "$accessor=$value"
            }
        }
        return "Diagnostics: factory=$factoryName; loggerConfig[$configDescription]."
    }

    // ==============================================================================================
    // Region 18 -- Content-Security-Policy: the nonce, per outcome (QA P6-1)
    // ==============================================================================================

    /**
     * One outcome, and whether its `Content-Security-Policy` is supposed to carry a nonce.
     *
     * @param capture produces the response for one leg, inside whatever fixture the outcome needs.
     *   A lambda rather than a request, because the 403 and the 404 need a target fixture and the
     *   others do not.
     */
    private class PolicyCase(
        val label: String,
        val expectedStatus: Long,
        /** True where the policy must carry a `'nonce-...'` token, false where it must not. */
        val nonced: Boolean,
        val capture: (Leg) -> Capture,
    )

    /**
     * The nonce in `Content-Security-Policy`, per outcome, compared leg to leg.
     *
     * QA P6-1. A retained handler does not RETURN its 400, 403 or 404 -- it throws, and
     * `mw.exceptions/api-exception-response` builds the response with
     * `:headers (mw.security/security-headers)`, called with NO arguments
     * (`src/metabase/server/middleware/exceptions.clj:59`). `add-security-headers*` then merges
     * response-first -- `(update response :headers #(merge %2 %1 cors-headers) headers)`
     * (`src/metabase/server/middleware/security.clj:566-587`) -- so on every retained 4xx it is that
     * nonce-less copy that survives. A module that simply RETURNS a 4xx sets no security header, so
     * the request-derived nonce-BEARING policy survived instead, and the ported leg's error responses
     * carried a nonce the retained leg's did not.
     *
     * ## Why this is a region of its own rather than rows of the equality factories
     *
     * [allowListedHeaders] cannot admit this header: the nonce is regenerated per request
     * (`security.clj:27-33,594`), so two legs, dispatched separately, can never agree on its value.
     * That is exactly why the divergence survived every other scenario in this file. Here the token
     * is measured for PRESENCE against the retained expectation, and then masked so the remainder of
     * the policy -- every directive and every source -- is still compared for equality. A change that
     * dropped `frame-ancestors`, or that answered a 4xx with the cache-far-future policy, fails on
     * that second comparison even though the nonce matched.
     *
     * ## The rows, and why the last three are as important as the first four
     *
     * The four client errors are the finding. The 200, the 204 and the host's own 404 are the control:
     * a fix that seeded security headers onto every response, or that reached the declined path where
     * the module returns no response at all, would take the nonce off responses that are measured as
     * MATCHING today. `RingTypes.toRingResponse` seeds the host's error headers in the `400..499`
     * window only, and these rows are what holds it to that.
     */
    @TestFactory
    @DisplayName("Content-Security-Policy: the nonce matches the retained leg on every outcome")
    fun securityPolicyNonceMatchesTheRetainedLegOnEveryOutcome(): List<DynamicNode> =
        listOf(
            PolicyCase("404 for an absent target", NOT_FOUND, nonced = false) { leg ->
                withTargetFixture("card", "target-absent") { targetId ->
                    dispatch(leg, request("post", targetUri("card", targetId), rastaToken))
                }
            },
            PolicyCase("403 for a denied target", FORBIDDEN, nonced = false) { leg ->
                withTargetFixture("card", "present-no-permissions") { targetId ->
                    dispatch(leg, request("post", targetUri("card", targetId), rastaToken))
                }
            },
            // The `{id}` validation 400, using the one id the route patterns ADMIT and the schema
            // refuses: `[1-9]\d*` matches it, and neither decoder can hold it. Measured as 400 on
            // both legs by [idsThatTheRoutePatternAdmitsAreAnsweredIdentically], which is why it is
            // the validation row here -- a non-positive id is DECLINED by the route pattern instead
            // and answered by the host, so it would measure the host's policy rather than the
            // module's.
            PolicyCase("400 for an id wider than Long", BAD_REQUEST, nonced = false) { leg ->
                withListFixture(emptyList()) {
                    dispatch(leg, request("post", "$URI_ROOT/card/99999999999999999999", rastaToken))
                }
            },
            // A fractional `item_id`, which both legs refuse: the retained decoder rewrites only a
            // number equal to its own round (AAP 0.10.2's validation contract), so this is the
            // validation 400 rather than a decode.
            PolicyCase("400 for an invalid ordering entry", BAD_REQUEST, nonced = false) { leg ->
                withListFixture(emptyList()) {
                    dispatch(
                        leg,
                        request("put", URI_ORDERING, rastaToken, """{"orderings":[{"type":"card","item_id":1.5}]}"""),
                    )
                }
            },
            PolicyCase("200 for the list", OK, nonced = true) { leg ->
                withListFixture(emptyList()) {
                    dispatch(leg, request("get", URI_ROOT, rastaToken))
                }
            },
            PolicyCase("204 for an empty ordering", NO_CONTENT, nonced = true) { leg ->
                withListFixture(emptyList()) {
                    dispatch(leg, request("put", URI_ORDERING, rastaToken, """{"orderings":[]}"""))
                }
            },
            PolicyCase("the host's 404 for an unmatched path", NOT_FOUND, nonced = true) { leg ->
                withListFixture(emptyList()) {
                    dispatch(leg, request("get", "$URI_ROOT/nope", rastaToken))
                }
            },
        ).map { case ->
            DynamicTest.dynamicTest(case.label) {
                val policies = Leg.entries.associateWith { leg -> policyOf(case, leg) }
                assertEquals(
                    policies.getValue(Leg.RETAINED),
                    policies.getValue(Leg.PORTED),
                    "The two legs' Content-Security-Policy differ beyond the nonce on ${case.label}.",
                )
            }
        }

    /**
     * One leg's `Content-Security-Policy` for one outcome, nonce asserted and then masked.
     *
     * The status is asserted first, because a policy read off the wrong response would compare two
     * headers that happen to agree. The nonce assertion is per leg rather than cross-leg for the same
     * reason the equality factories assert per-leg facts: two legs agreeing on a WRONG answer is
     * still a failure, and here the retained expectation is known from the measurement QA recorded.
     */
    private fun policyOf(case: PolicyCase, leg: Leg): String {
        val capture = case.capture(leg)
        assertEquals(
            case.expectedStatus,
            capture.status,
            "${leg.label} (${case.label}): the outcome is not the one this row is about. " +
                "Body: ${render(capture.body)}",
        )
        val policy = capture.headers[SECURITY_POLICY_HEADER]
            ?: fail(
                "${leg.label} (${case.label}): the response carries no $SECURITY_POLICY_HEADER, and " +
                    "`add-security-headers` sets one on every response.",
            )
        assertEquals(
            case.nonced,
            SECURITY_POLICY_NONCE.containsMatchIn(policy),
            "${leg.label} (${case.label}): the policy ${if (case.nonced) "must" else "must not"} carry a " +
                "nonce. `security-headers` called with no arguments produces the nonce-less policy, which " +
                "is what a retained 4xx carries and what a module-reported 4xx must carry too " +
                "(`src/metabase/server/middleware/exceptions.clj:59`). Policy: ${render(policy)}",
        )
        return SECURITY_POLICY_NONCE.replace(policy, SECURITY_POLICY_NONCE_TOKEN)
    }
}
