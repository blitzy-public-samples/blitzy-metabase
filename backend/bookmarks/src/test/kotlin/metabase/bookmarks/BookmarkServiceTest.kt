/*
 * Metabase Kotlin/JVM backend pilot — orchestration units for the `bookmarks` module's service layer.
 *
 * User-specified rules: `review_rules` reports "No user rules provided." — one line, the whole
 * document — so no project rule governs this file and nothing below is written on a rule's behalf
 * (AAP §0.8, §0.11.2). Their absence is not licence to lower the bar; what binds instead is the plan,
 * and each constraint below shapes something concrete here:
 *
 *   - **One seam, enforced on bytecode.** This file names exactly four interop types —
 *     `BoundaryFacade`, `TargetKind`, `AccessResult`, `ContentCheck` — four of the eight the seam
 *     allow-list carries, and nothing else from that package: no facade implementation, no runtime
 *     helper, no data source, no Ring conversion, no scope guard, no entry point, no class loader.
 *     It names no retained-runtime type at all, in code or in a string literal. Both gates read the
 *     TEST source set as well as the main one (`backend/build.gradle.kts:1596-1625`), so provenance is
 *     cited the way a human reads it — `api.clj:53-58`, `models/bookmark.clj:180-187` — and never as a
 *     dotted namespace form.
 *   - **Delegate decisions, never replicate them.** The recording facade below is a pure recorder
 *     plus a scripted answer. It contains no `if`, no target-dependent branch and no permission rule
 *     of any kind: every method records its arguments and returns a value the test set. A fake that
 *     reasoned about who may read what would be a second, divergent permission implementation, which
 *     is precisely what the boundary exists to prevent. When a test needs a `Denied`, it scripts one.
 *   - **Synchronous dispatch only.** No executor, thread, pool, future or coroutine appears here —
 *     including in the ordering test, which asserts a sequence by *recorded call order* rather than by
 *     racing anything. Every fake is deliberately non-thread-safe for the same reason: the code under
 *     test is synchronous, so there is nothing to synchronise, and a synchronised collection would
 *     imply a concurrency the plan forbids.
 *   - **The wire format is frozen.** Two of the four refusals carry text that reaches the client
 *     verbatim, so they are asserted with exact equality and never with `contains`: the duplicate's
 *     `Bookmark already exists` (`api.clj:57`) and the collection content rejection, whose message
 *     arrives from the boundary and must not be re-cased, re-worded, prefixed or templated.
 *   - **Hermeticism.** `:bookmarks:test` has no JDBC driver, no connection pool, no Metabase harness
 *     and no mocking library, and the build cannot acquire one — the version catalog is the only place
 *     a version may be stated and `settings.gradle.kts` forbids a module-level repository. Every
 *     double below is therefore a hand-written private class, and nothing here opens a database, boots
 *     a Spring context or executes a statement. Anything that genuinely needs a database lives in
 *     `:module-verification`.
 *   - **Read-only references.** No file under `src/metabase/bookmarks/` or `test/metabase/bookmarks/`
 *     was edited to make an assertion here pass, and none needed to be.
 *
 * ## What this class is for, and what it must not become
 *
 * `BookmarkService` is where the four retained `defendpoint` bodies became four methods, and the
 * single most easily broken thing about that translation is the *order of the steps in the create
 * path* — because each failure is a different status code, so a reordering is silently observable.
 * That order is this class's subject. `backend/bookmarks/PARITY.md` §8 records it as carrying **none**
 * of the 36 ported assertions, and it must not be counted towards them: the retained code expresses
 * this ordering inline inside `defendpoint` bodies and never unit-tests it, so everything here is new
 * coverage of a decision the port had to make explicit.
 *
 * It is emphatically not the place for: HTTP dispatch, status mapping, headers or JSON bodies
 * (`BookmarkControllerTest`); the normalizer's own eight-step pipeline
 * (`BookmarkResultNormalizerTest`); the engine branches (`DialectTest`); anything needing a database
 * (`:module-verification`); the facade's own allow/deny fidelity against native calls
 * (`BoundaryFacadeParityTest` — the recorder here is a *stand-in*, and proves nothing about the real
 * boundary); or OAuth scope enforcement, which lives at the request layer.
 *
 * Section 7 is the one carve-out from that sentence, and it is a narrow one stated rather than
 * quietly taken. `HostServletResponse` has no test class of its own and cannot be given one — AAP
 * §0.4.1 and §0.5.1 fix this folder at exactly four files — and the invariant in question, that every
 * ordinary mutator honours `isCommitted`, is unreachable from dispatch: nothing in a normal
 * `/api/bookmark` request commits the response, so the rule has no observable effect in
 * `BookmarkControllerTest` and would go unasserted wherever it was left. Section 7 therefore
 * constructs the adapter directly and asserts that one invariant. It asserts no status mapping, no
 * JSON body, no wire-contract header value and no route, and it involves no controller, converter or
 * dispatcher — so the boundary the sentence above draws is intact everywhere it matters.
 *
 * Section 8 is the second such carve-out, and it is stated for the same reason. `SqlIntegrityViolations`
 * is declared in `db/Dialect.kt`, so its natural home would be `DialectTest`; it lands here because it
 * is the classification half of the create path's duplicate translation — the resolution of QA finding
 * **F9-1**, whose other half is the ordering of the create steps that is already this class's subject —
 * and because the four-file limit above forbids a fifth file for it. It is a pure function of a
 * [Throwable] with no database, no engine and no dialect in reach, so nothing in section 8 overlaps
 * `DialectTest`'s subject (the three engine branches) and nothing there needs to move. The end-to-end
 * behaviour it gates — one 200, one exact 400 and exactly one committed row under real concurrency on
 * a real engine — is asserted where it is real, in `:module-verification`'s
 * `BookmarkConcurrentCreateTest`.
 *
 * ## Three measured facts that decide how these assertions are written
 *
 * Each of these is a property of the code and the classpath as they actually are, established by
 * reading them, and each would otherwise produce a test that fails — or passes — for a reason
 * unrelated to what it asserts.
 *
 *  1. **`@ParameterizedTest` does not exist on this classpath.** `backend/bookmarks/build.gradle.kts`
 *     declares exactly two test dependencies: `kotlin-test-junit5`, which brings `junit-jupiter-api`,
 *     and `spring-test`, which brings `spring-core`. `junit-jupiter-params` is on neither, so
 *     `@ParameterizedTest` and `@EnumSource` would not compile, and adding them is not an option this
 *     file has — a new dependency or repository is exactly the workaround the hermeticism constraint
 *     forbids. The five-target sweeps are therefore `@TestFactory` with `DynamicTest`, which ships in
 *     `junit-jupiter-api` itself and reports one individually named test per case. Exhaustiveness is
 *     undiminished: the cases are generated from `TargetKind.entries`, so a sixth member produces a
 *     sixth case here rather than being quietly skipped, and [theTargetVocabularyIsExactlyFiveMembers]
 *     fails outright. The two sibling test classes in this module reached the same conclusion.
 *  2. **The two-transaction ordering split is not observable at this layer.**
 *     `BookmarkOrderingRepository` exposes a *single* method, `replaceOrdering`, and the deliberately
 *     non-atomic delete-commits-then-insert-commits sequence (AAP §0.7.2, which explicitly withdraws
 *     an earlier proposal to wrap the pair) lives inside its Exposed implementation, behind that one
 *     call. A fake cannot observe two commits through a one-method interface, and inventing a
 *     two-method fake would assert a shape the production interface does not have. What this class
 *     asserts instead is the service's whole obligation in that split: **exactly one** delegated call,
 *     the caller's list passed through verbatim, and no short circuit — see
 *     [theOrderingReplacementIsOneDelegatedCallAndIsDeliberatelyNotWrapped]. The commit boundaries
 *     themselves are asserted where they are real, against a live engine, in `:module-verification`.
 *  3. **`deleteBookmark` short-circuits an id no item-id column could hold.** `ms/PositiveInt` admits
 *     a value beyond 32-bit range while every item-id column is a 32-bit `integer`, so the retained
 *     delete simply matches nothing and answers 204; the port reproduces that by not issuing the
 *     statement, rather than narrowing and risking a wrap onto a different bookmark of the same
 *     caller. That behaviour is pinned as implemented ([deleteOfAnIdBeyondColumnRangeIssuesNoStatement]),
 *     together with the boundary case that must still be issued, and with the deliberate asymmetry
 *     that `createBookmark` has no such guard.
 *
 * ## Determinism
 *
 * No clock, no randomness, no sleep, no ambient state. Every timestamp is a parsed literal instant,
 * every id is a constant, and every test builds its own [Fixture], so no test can be affected by the
 * order in which the others ran — including the dynamic cases, which construct one per case rather
 * than sharing the class-level fixture.
 */
package metabase.bookmarks

import metabase.bookmarks.db.BookmarkCreateOutcome
import metabase.bookmarks.db.BookmarkOrderingEntry
import metabase.bookmarks.db.BookmarkOrderingRepository
import metabase.bookmarks.db.BookmarkRepository
import metabase.bookmarks.db.BookmarkRow
import metabase.bookmarks.db.BookmarksUnionQuery
import metabase.bookmarks.db.SqlIntegrityViolations
import metabase.bookmarks.db.TimestampStorage
import metabase.bookmarks.service.BookmarkAccessDeniedException
import metabase.bookmarks.service.BookmarkAlreadyExistsException
import metabase.bookmarks.service.BookmarkContentRejectedException
import metabase.bookmarks.service.BookmarkResultNormalizer
import metabase.bookmarks.service.BookmarkService
import metabase.bookmarks.service.BookmarkServiceException
import metabase.bookmarks.service.BookmarkTargetNotFoundException
import metabase.bookmarks.service.BookmarkTargets
import metabase.bookmarks.servlet.HostServletResponse
import metabase.bookmarks.web.dto.BookmarkOrderingDto
import metabase.bookmarks.web.dto.BookmarkRowDto
import metabase.compat.AccessResult
import metabase.compat.BoundaryFacade
import metabase.compat.ContentCheck
import metabase.compat.TargetKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.sql.SQLException
import java.sql.SQLIntegrityConstraintViolationException
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Orchestration units for [BookmarkService] and the wire vocabulary it declares.
 *
 * Every test constructs its collaborators by hand and injects them through the constructor, which is
 * the whole payoff of the module's constructor-injection mandate (AAP §0.4.5): the create path's
 * ordering is asserted without a database, a container or a mocking library.
 */
class BookmarkServiceTest {

    // ---------------------------------------------------------------------------------------------
    // Recorded events. Names only — an event carries its arguments so that one ordered list of
    // strings is enough to assert a cross-collaborator sequence, which is what the create path needs.
    // ---------------------------------------------------------------------------------------------

    private companion object {

        /** The principal every fixture scripts, standing in for a bound `*current-user-id*`. */
        const val USER_ID: Int = 41

        /** A second principal, used only to show the resolved id is the one that propagates. */
        const val OTHER_USER_ID: Int = 7

        /** Identity resolution, the first step of all four operations. */
        const val EVENT_CURRENT_USER_ID: String = "facade.currentUserId"

        /** The read check of `api.clj:54`. */
        const val EVENT_CHECK_READ: String = "facade.checkRead"

        /** The write check no endpoint performs — see [noOperationEverCallsCheckWrite]. */
        const val EVENT_CHECK_WRITE: String = "facade.checkWrite"

        /** The collection content validation of `models/bookmark.clj:189-191`. */
        const val EVENT_CHECK_ALLOWED_CONTENT: String = "facade.checkAllowedContent"

        /** The duplicate probe of `api.clj:55-57`, inside the repository's create. */
        const val EVENT_DUPLICATE_PROBE: String = "repository.duplicateProbe"

        /** The pre-insert callback, between the probe and the INSERT. */
        const val EVENT_PRE_INSERT: String = "repository.preInsert"

        /** The INSERT of `api.clj:58`. */
        const val EVENT_INSERT: String = "repository.insert"

        /** The read-back that makes the response the persisted row. */
        const val EVENT_READ_BACK: String = "repository.readBack"

        /** The delete of `api.clj:71-73`. */
        const val EVENT_DELETE: String = "repository.delete"

        /** The ordering replacement of `models/bookmark.clj:184-187`. */
        const val EVENT_REPLACE_ORDERING: String = "orderingRepository.replaceOrdering"

        /** The list query of `api.clj:42`. */
        const val EVENT_LIST_QUERY: String = "unionQuery.bookmarksForUser"

        /**
         * A rejection text taken verbatim from the enterprise content validator
         * (`library/validation.clj:13`), used to prove the message crosses the service unaltered.
         */
        const val REJECTION_MESSAGE: String = "Cannot add anything to the Library collection"

        /**
         * The observed baseline `created_at` from a real `POST /api/bookmark/collection/1` on H2 —
         * six fractional digits, offset rendered as `Z`. Parsed rather than generated, so the
         * assertion on the rendered form is deterministic.
         */
        val CREATED_AT: Instant = Instant.parse("2026-08-22T23:55:00.594648Z")

        /**
         * [CREATED_AT] as the retained stack renders it when the driver's offset is UTC.
         *
         * This is the rendering on **all three** engines under a UTC host: PostgreSQL because
         * PgJDBC normalises `timestamptz` to UTC, H2 because a UTC host stores a UTC offset, and
         * MySQL because the retained reader shifts the naive wall clock to offset 0
         * (`src/metabase/app_db/jdbc_protocols.clj:135`). The offset is written `Z`, not `+00:00`,
         * because that is what `DateTimeFormatter.ISO_OFFSET_DATE_TIME` — the formatter behind
         * `:iso-offset-date-time` (`src/metabase/util/date_2.clj:59-67`) — emits at offset 0.
         */
        const val CREATED_AT_RENDERED_UTC: String = "2026-08-22T23:55:00.594648Z"

        /**
         * The same instant rendered at `+02:00`, which is what H2 reports on a host two hours ahead
         * of UTC and what the retained stack then renders verbatim.
         *
         * Written out rather than computed, so the expectation is a literal a reader can check
         * against the instant above by hand: 23:55 UTC on the 22nd is 01:55 on the 23rd at `+02:00`.
         */
        const val CREATED_AT_RENDERED_PLUS_TWO: String = "2026-08-23T01:55:00.594648+02:00"

        /** The offset [CREATED_AT_RENDERED_PLUS_TWO] is rendered at. */
        val OFFSET_PLUS_TWO: ZoneOffset = ZoneOffset.ofHours(2)

        /** The surrogate key a scripted read-back reports. Arbitrary, fixed, and never predicted. */
        const val ROW_ID: Long = 1234L

        // Section 7's local vocabulary. None of these is a wire contract: the statuses are chosen to
        // be visibly different from one another and the header names are deliberately not names any
        // `/api/bookmark` response carries, so a mistake here cannot be mistaken for a parity claim.

        /** A status a caller sets before committing, in section 7. */
        const val HTTP_NO_CONTENT: Int = 204

        /** The status `sendError` reports in section 7. */
        const val HTTP_NOT_FOUND: Int = 404

        /** The status a post-commit `setStatus` attempts, and must not achieve. */
        const val HTTP_SERVER_ERROR: Int = 500

        /** A header section 7 writes to, then tries to mutate after a commit. */
        const val FIRST_HEADER: String = "X-Parity-First"

        /** A second header, so an unrelated name is shown to be left alone. */
        const val SECOND_HEADER: String = "X-Parity-Second"

        /**
         * The physical item-id column of [target]'s bookmark table.
         *
         * Selected by ordinal against [BookmarkRowDto.ITEM_ID_COLUMNS] rather than by a `when` of its
         * own, because both orders are read from the same source — the `lookup` map at
         * `api.clj:25-31`, whose key order is also the `Models` order at `:14-17`. That the two agree
         * is itself asserted, in [theItemIdColumnsAgreeWithTheWireVocabulary], so this helper rests on
         * a pinned invariant rather than on a coincidence.
         */
        fun columnFor(target: TargetKind): String = BookmarkRowDto.ITEM_ID_COLUMNS[target.ordinal]

        /**
         * A persisted row as the repository would have read one back.
         *
         * Every value is fixed: the surrogate key, the instant and the storage class are constants, so
         * no assertion below depends on a clock, on a sequence or on the engine the suite runs against.
         *
         * The driver-reported offset is deliberately **not** a parameter. It matters to two cases out
         * of the whole file, and `BookmarkRow` is a data class, so those two say
         * `rowFor(...).copy(createdAtOffset = ...)` at the point where the offset is the subject —
         * which reads better there and keeps this helper's parameter list at the five values every
         * other caller actually varies.
         */
        fun rowFor(
            target: TargetKind,
            itemId: Long,
            userId: Long,
            storage: TimestampStorage = TimestampStorage.ZONED,
            id: Long = ROW_ID,
        ): BookmarkRow = BookmarkRow(
            id = id,
            userId = userId,
            itemId = itemId,
            itemIdColumnName = columnFor(target),
            createdAt = CREATED_AT,
            timestampStorage = storage,
        )

        /**
         * The one item-id member [target] should populate on a response row.
         *
         * An exhaustive `when` with no `else`, so a sixth [TargetKind] fails compilation here — which
         * is the same guarantee the production bijection gives itself.
         */
        fun itemIdMemberOf(row: BookmarkRowDto, target: TargetKind): Long? = when (target) {
            TargetKind.CARD -> row.cardId
            TargetKind.DASHBOARD -> row.dashboardId
            TargetKind.COLLECTION -> row.collectionId
            TargetKind.DOCUMENT -> row.documentId
            TargetKind.EXPLORATION -> row.explorationId
        }

        /**
         * The four item-id members [target] must leave `null`.
         *
         * `@JsonInclude(NON_NULL)` drops them, which is how the response keeps exactly four keys —
         * so "the other four are null" is a wire-shape assertion, not an implementation detail.
         */
        fun otherItemIdMembersOf(row: BookmarkRowDto, target: TargetKind): List<Long?> =
            TargetKind.entries.filter { it != target }.map { itemIdMemberOf(row, it) }

        /**
         * A minimal list-query row for [type], keyed by the aliases the retained SELECT list projects.
         *
         * The alias strings come from [BookmarksUnionQuery]'s own constants rather than from literals
         * here, so a rename cannot leave this fixture agreeing with nothing. `name` is supplied under
         * the alias that belongs to [type], because the normalizer removes the projections of every
         * other type before unqualifying (`models/bookmark.clj:51-62`).
         */
        fun listRow(type: String, itemId: Long, name: String, nameAlias: String): Map<String, Any?> =
            mapOf(
                BookmarksUnionQuery.ALIAS_CREATED_AT to CREATED_AT,
                BookmarksUnionQuery.ALIAS_TYPE to type,
                BookmarksUnionQuery.ALIAS_ITEM_ID to itemId,
                nameAlias to name,
            )

        /** A validated ordering element, as the controller would hand one over after bean validation. */
        fun ordering(type: String, itemId: Long): BookmarkOrderingDto =
            BookmarkOrderingDto(type = type, itemId = itemId)
    }

    /**
     * An ordered journal of every collaborator call, shared by all four doubles.
     *
     * One journal rather than one per double, because the assertions that matter here are *across*
     * collaborators: that the facade's read check precedes the repository's duplicate probe, and that
     * the content callback falls between that probe and the INSERT. Per-double logs could not express
     * either without a clock or a counter.
     *
     * Deliberately not thread-safe: the code under test is synchronous by contract (AAP §0.7.3), so
     * there is nothing to synchronise, and a synchronised list here would imply otherwise.
     */
    private class CallJournal {
        private val events = mutableListOf<String>()

        /** Appends one event, whose text already carries its arguments. */
        fun record(event: String) {
            events += event
        }

        /** An immutable snapshot, so an assertion cannot be invalidated by a later call. */
        fun events(): List<String> = events.toList()

        /** The event names only, with arguments stripped — for order assertions that ignore values. */
        fun names(): List<String> = events.map { it.substringBefore('(') }

        /** How many times [name] was recorded, whatever its arguments. */
        fun countOf(name: String): Int = names().count { it == name }
    }

    /**
     * The recording stand-in for the interop boundary: a pure recorder plus a scripted answer.
     *
     * There is no branch anywhere in this class. Each method records its arguments and returns the
     * value the test assigned, so it cannot embody a permission rule even by accident — which is the
     * point (AAP §0.2.4, "delegate decisions, never replicate them"). A test that needs a particular
     * outcome states that outcome; it never describes a situation from which one could be derived.
     *
     * The real boundary's fidelity against native calls is asserted by its own 342-case matrix in
     * `:clojure-compat:test`. Nothing here speaks to that, and nothing here should.
     */
    private class RecordingFacade(private val journal: CallJournal) : BoundaryFacade {

        /** The principal this facade reports. `null` models an unbound thread. */
        var scriptedUserId: Int? = USER_ID

        /** The answer every [checkRead] returns. */
        var scriptedRead: AccessResult = AccessResult.Allowed

        /** The answer every [checkWrite] returns. Scripted so that a stray call would still work. */
        var scriptedWrite: AccessResult = AccessResult.Allowed

        /** The answer every [checkAllowedContent] returns. */
        var scriptedContent: ContentCheck = ContentCheck.Ok

        /** Every `(target, id)` pair the service asked a read question about, in order. */
        val readArguments = mutableListOf<Pair<TargetKind, Long>>()

        /** Every collection id the service asked a content question about, in order. */
        val contentArguments = mutableListOf<Long>()

        override fun currentUserId(): Int? {
            journal.record(EVENT_CURRENT_USER_ID)
            return scriptedUserId
        }

        override fun checkRead(target: TargetKind, id: Long): AccessResult {
            journal.record("$EVENT_CHECK_READ(${target.name},$id)")
            readArguments += target to id
            return scriptedRead
        }

        override fun checkWrite(target: TargetKind, id: Long): AccessResult {
            journal.record("$EVENT_CHECK_WRITE(${target.name},$id)")
            return scriptedWrite
        }

        override fun checkAllowedContent(collectionId: Long): ContentCheck {
            journal.record("$EVENT_CHECK_ALLOWED_CONTENT($collectionId)")
            contentArguments += collectionId
            return scriptedContent
        }
    }

    /** One recorded `create` call: the three values the service passed. */
    private data class CreateCall(val target: TargetKind, val itemId: Long, val userId: Long)

    /** One recorded `delete` call: the three values the service passed. */
    private data class DeleteCall(val target: TargetKind, val itemId: Long, val userId: Long)

    /** One recorded `replaceOrdering` call: the principal, and the list exactly as it arrived. */
    private data class ReplaceCall(val userId: Long, val orderings: List<BookmarkOrderingEntry>)

    /**
     * The fake write repository, which reproduces the *sequence* its interface documents and nothing
     * else: the duplicate probe, then — only when no row existed — the caller's pre-insert callback,
     * then the INSERT, then the read-back.
     *
     * That sequence is not decoration. It is what makes
     * [theContentCallbackFiresAfterTheDuplicateProbeAndBeforeTheInsert] an assertion rather than an
     * assumption: the callback's position is the repository's contract, and a fake that invoked it
     * before the probe, or on the already-exists path, would let a service reordering pass unnoticed.
     * The already-exists path deliberately does not invoke it, mirroring `api/check` short-circuiting
     * before `t2/insert-returning-instances!` is ever reached (`api.clj:55-58`).
     *
     * The one `if` in this class is that documented short circuit, driven entirely by [existing],
     * which the test sets. There is no other branch, and no authorization or validation logic at all.
     */
    private class FakeBookmarkRepository(private val journal: CallJournal) : BookmarkRepository {

        /** Whether the duplicate probe reports a row already present. */
        var existing: Boolean = false

        /** The row the read-back yields. When `null`, [rowFor] builds one for the target. */
        var scriptedRow: BookmarkRow? = null

        /** What the delete reports it removed. The service must not branch on this. */
        var deletedRowCount: Int = 1

        /** Every `create` call, in order. */
        val createCalls = mutableListOf<CreateCall>()

        /** Every `delete` call, in order. */
        val deleteCalls = mutableListOf<DeleteCall>()

        override fun create(
            target: TargetKind,
            itemId: Long,
            userId: Long,
            preInsert: () -> Unit,
        ): BookmarkCreateOutcome {
            createCalls += CreateCall(target, itemId, userId)
            journal.record("$EVENT_DUPLICATE_PROBE(${target.name},$itemId,$userId)")
            if (existing) {
                return BookmarkCreateOutcome.AlreadyExists
            }
            // Recorded at the point control passes to the callback, so the hook's position is
            // observable for all five targets — not only for the collection, whose callback happens
            // to record a facade call of its own.
            journal.record(EVENT_PRE_INSERT)
            preInsert()
            journal.record("$EVENT_INSERT(${target.name},$itemId,$userId)")
            val row = scriptedRow ?: rowFor(target, itemId, userId)
            journal.record("$EVENT_READ_BACK(${row.id})")
            return BookmarkCreateOutcome.Created(row)
        }

        override fun delete(target: TargetKind, itemId: Long, userId: Long): Int {
            deleteCalls += DeleteCall(target, itemId, userId)
            journal.record("$EVENT_DELETE(${target.name},$itemId,$userId)")
            return deletedRowCount
        }
    }

    /**
     * The fake ordering repository.
     *
     * A single method, because the production interface has a single method: the non-atomic
     * delete-then-insert split is inside its Exposed implementation and is asserted against a live
     * engine in `:module-verification`. What this fake captures is everything the service is
     * responsible for — that it delegates once, with the caller's list untouched.
     *
     * The list is snapshotted on arrival so a later mutation by anything else could not retroactively
     * change what an assertion sees.
     */
    private class FakeOrderingRepository(private val journal: CallJournal) : BookmarkOrderingRepository {

        /** Every `replaceOrdering` call, in order. */
        val calls = mutableListOf<ReplaceCall>()

        override fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int {
            calls += ReplaceCall(userId, orderings.toList())
            journal.record("$EVENT_REPLACE_ORDERING($userId,${orderings.size})")
            return orderings.size
        }
    }

    /**
     * The fake list query, which returns whatever rows the test scripted, in that order.
     *
     * It never sorts, filters or re-keys, so any reordering seen in a result is the service's — and
     * the service must not reorder, because `ORDER BY bookmark_ordering.ordering, created_at DESC`
     * is authoritative and its NULL position differs by engine on purpose
     * (`models/bookmark.clj:172-177`).
     */
    private class FakeUnionQuery(private val journal: CallJournal) : BookmarksUnionQuery {

        /** The rows the next call yields. */
        var rows: List<Map<String, Any?>> = emptyList()

        /** Every user id the service queried for, in order. */
        val userIds = mutableListOf<Int>()

        override fun bookmarksForUser(userId: Int): List<Map<String, Any?>> {
            journal.record("$EVENT_LIST_QUERY($userId)")
            userIds += userId
            return rows
        }
    }

    /**
     * One service under test with its four doubles and the real normalizer.
     *
     * The normalizer is the genuine [BookmarkResultNormalizer] — it is a pure function with a no-arg
     * constructor, and faking a pure function would prove nothing about the pipeline a row actually
     * travels. Its own eight-step behaviour is `BookmarkResultNormalizerTest`'s subject; here it is
     * used as a collaborator so that [listBookmarks] is asserted end to end within this layer.
     *
     * A fresh instance per test, and per dynamic case, is what makes every assertion below
     * independent of execution order.
     */
    private class Fixture {
        val journal = CallJournal()
        val facade = RecordingFacade(journal)
        val repository = FakeBookmarkRepository(journal)
        val orderingRepository = FakeOrderingRepository(journal)
        val unionQuery = FakeUnionQuery(journal)
        val service = BookmarkService(
            facade,
            repository,
            orderingRepository,
            unionQuery,
            BookmarkResultNormalizer(),
        )
    }

    private lateinit var fixture: Fixture

    @BeforeEach
    fun setUp() {
        fixture = Fixture()
    }

    // =============================================================================================
    // 1. The create path, statement for statement — `api.clj:48-58`
    //
    //     (let [[item-model bookmark-model item-key] (lookup model)]   ; :53
    //       (api/read-check item-model id)                             ; :54
    //       (api/check (not (t2/exists? bookmark-model item-key id
    //                                   :user_id api/*current-user-id*))
    //                  [400 "Bookmark already exists"])                ; :55-57
    //       (first (t2/insert-returning-instances! bookmark-model
    //                {item-key id :user_id api/*current-user-id*})))   ; :58
    //
    // Each failure below is a different status code, so the ORDER of these steps is observable and
    // is asserted rather than assumed (AAP §0.9.1.1).
    // =============================================================================================

    @Test
    @DisplayName("create: identity, then the read check, then the duplicate probe, then the insert — api.clj:53-58")
    fun createFollowsTheRetainedSequenceExactly() {
        fixture.service.createBookmark(TargetKind.CARD, 7L)

        assertEquals(
            listOf(
                EVENT_CURRENT_USER_ID,
                EVENT_CHECK_READ,
                EVENT_DUPLICATE_PROBE,
                EVENT_PRE_INSERT,
                EVENT_INSERT,
                EVENT_READ_BACK,
            ),
            fixture.journal.names(),
            "The create path must resolve the caller, read-check the item, probe for a duplicate and " +
                "only then insert and read back, in that order and with nothing else in between.",
        )
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
            "A card's pre-insert callback is a no-op: only the collection bookmark model carries a " +
                "content hook, so no content question is asked here even though the callback ran.",
        )
    }

    @Test
    @DisplayName("create: an absent target is 404 and the repository is never consulted — api.clj:54")
    fun createOfAnAbsentTargetIsNotFoundAndTouchesNoRepository() {
        fixture.facade.scriptedRead = AccessResult.NotFound

        val failure = assertFailsWith<BookmarkTargetNotFoundException> {
            fixture.service.createBookmark(TargetKind.CARD, 7L)
        }

        assertEquals(
            BookmarkServiceException.STATUS_NOT_FOUND,
            failure.status,
            "A target that does not exist must answer 404, the first arm of read-check.",
        )
        assertNull(
            failure.message,
            "The 404 body is internationalised in the retained code, so the message belongs to the " +
                "web layer and must not be invented here.",
        )
        assertTrue(
            fixture.repository.createCalls.isEmpty(),
            "The read check precedes the duplicate probe, so a 404 must issue no statement at all.",
        )
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_DUPLICATE_PROBE),
            "No duplicate probe may be recorded once the read check has refused.",
        )
    }

    @Test
    @DisplayName("create: a denied target is 403 and the repository is never consulted — api.clj:54")
    fun createOfADeniedTargetIsForbiddenAndTouchesNoRepository() {
        fixture.facade.scriptedRead = AccessResult.Denied

        val failure = assertFailsWith<BookmarkAccessDeniedException> {
            fixture.service.createBookmark(TargetKind.CARD, 7L)
        }

        assertEquals(
            BookmarkServiceException.STATUS_FORBIDDEN,
            failure.status,
            "A target that exists but may not be read must answer 403, the second arm of read-check.",
        )
        assertNull(
            failure.message,
            "The 403 body is internationalised in the retained code; the web layer owns it.",
        )
        assertTrue(
            fixture.repository.createCalls.isEmpty(),
            "A 403 must issue no statement either.",
        )
    }

    @Test
    @DisplayName("create: 404 precedes 403 — check-404 at api/common.clj:338 runs before check-403 at :340")
    fun notFoundIsNeverCollapsedIntoDeniedForTheSameTargetAndId() {
        val absent = Fixture().apply { facade.scriptedRead = AccessResult.NotFound }
        val denied = Fixture().apply { facade.scriptedRead = AccessResult.Denied }

        val absentFailure = assertFailsWith<BookmarkTargetNotFoundException> {
            absent.service.createBookmark(TargetKind.CARD, 7L)
        }
        val deniedFailure = assertFailsWith<BookmarkAccessDeniedException> {
            denied.service.createBookmark(TargetKind.CARD, 7L)
        }

        assertEquals(
            BookmarkServiceException.STATUS_NOT_FOUND,
            absentFailure.status,
            "read-check runs check-404 first, so a non-existent target is 404 and never 403.",
        )
        assertEquals(
            BookmarkServiceException.STATUS_FORBIDDEN,
            deniedFailure.status,
            "Only an existing-but-unreadable target reaches check-403.",
        )
        assertTrue(
            absentFailure.status != deniedFailure.status,
            "A boolean permission answer would collapse these two into one status; the boundary's " +
                "result is three-valued precisely so that it cannot.",
        )
        assertEquals(
            listOf(TargetKind.CARD to 7L),
            absent.facade.readArguments,
            "The question asked is about the ITEM model and its id — never about the bookmark row.",
        )
    }

    @TestFactory
    @DisplayName(
        "create: a duplicate is 400 'Bookmark already exists' for every one of the five targets " +
            "— api.clj:55-57"
    )
    fun aDuplicateIsRejectedIdenticallyForEveryTarget(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("${BookmarkTargets.wireNameOf(target)} bookmark already exists") {
                val local = Fixture().apply { repository.existing = true }

                val failure = assertFailsWith<BookmarkAlreadyExistsException> {
                    local.service.createBookmark(target, 7L)
                }

                assertEquals(
                    "Bookmark already exists",
                    failure.message,
                    "The duplicate message is a plain, un-internationalised literal in the retained " +
                        "source and reaches the client verbatim, so it is asserted exactly.",
                )
                assertEquals(
                    BookmarkServiceException.MESSAGE_BOOKMARK_ALREADY_EXISTS,
                    failure.message,
                    "The constant the service publishes must hold that same text.",
                )
                assertEquals(
                    BookmarkServiceException.STATUS_BAD_REQUEST,
                    failure.status,
                    "api/check maps the duplicate to 400, not to 409.",
                )
                assertEquals(
                    0,
                    local.journal.countOf(EVENT_INSERT),
                    "The duplicate short-circuits before the insert.",
                )
                assertEquals(
                    0,
                    local.journal.countOf(EVENT_PRE_INSERT),
                    "api/check short-circuits before insert-returning-instances! is reached, so the " +
                        "before-insert hook does not fire either.",
                )
                assertEquals(
                    0,
                    local.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
                    "In particular the collection content validation must not run on a duplicate: " +
                        "answering its 400 there would replace 'Bookmark already exists'.",
                )
            }
        }

    @Test
    @DisplayName(
        "create: the content callback fires after the duplicate probe and before the insert " +
            "— models/bookmark.clj:189-191"
    )
    fun theContentCallbackFiresAfterTheDuplicateProbeAndBeforeTheInsert() {
        // The retained check is not in the handler at all: it is a before-insert hook on the
        // collection bookmark model, so it fires INSIDE the insert and therefore AFTER the duplicate
        // check at api.clj:55-57. Exposed has no lifecycle hook, so the port passes it as an explicit
        // pre-insert callback — explicit, but not earlier. Hoisting it would answer a content 400
        // where the baseline answers 'Bookmark already exists'.
        fixture.service.createBookmark(TargetKind.COLLECTION, 3L)

        assertEquals(
            listOf(
                EVENT_CURRENT_USER_ID,
                EVENT_CHECK_READ,
                EVENT_DUPLICATE_PROBE,
                EVENT_PRE_INSERT,
                EVENT_CHECK_ALLOWED_CONTENT,
                EVENT_INSERT,
                EVENT_READ_BACK,
            ),
            fixture.journal.names(),
            "The content validation sits strictly between the duplicate probe and the insert, reached " +
                "through the pre-insert callback rather than hoisted ahead of the probe.",
        )
        assertEquals(
            listOf(3L),
            fixture.facade.contentArguments,
            "The argument is the bookmarked collection's own id, which is what " +
                "(:collection_id bookmark) supplies at models/bookmark.clj:190.",
        )
    }

    @TestFactory
    @DisplayName("create: the content validation runs for collection alone — models/bookmark.clj:189-191")
    fun theContentValidationRunsForCollectionAndForNoOtherTarget(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("${BookmarkTargets.wireNameOf(target)} target") {
                val local = Fixture()

                local.service.createBookmark(target, 3L)

                val expected = if (target == TargetKind.COLLECTION) 1 else 0
                assertEquals(
                    expected,
                    local.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
                    "Only the collection bookmark model carries a before-insert content hook, so the " +
                        "other four targets must never ask the boundary a content question.",
                )
            }
        }

    @Test
    @DisplayName(
        "create: a content rejection is 400 carrying the boundary's message verbatim " +
            "— library/validation.clj:32"
    )
    fun aContentRejectionIsBadRequestCarryingTheBoundaryMessageUnaltered() {
        fixture.facade.scriptedContent = ContentCheck.Rejected(REJECTION_MESSAGE)

        val failure = assertFailsWith<BookmarkContentRejectedException> {
            fixture.service.createBookmark(TargetKind.COLLECTION, 3L)
        }

        assertEquals(
            REJECTION_MESSAGE,
            failure.message,
            "The human-readable text is the retained exception's message, and it crosses this layer " +
                "unaltered: no re-casing, no re-wording, no prefix and no template.",
        )
        assertEquals(
            BookmarkServiceException.STATUS_BAD_REQUEST,
            failure.status,
            "The retained throw carries {:status-code 400}, so this is a 400 and not a 403 — which is " +
                "exactly why the content check is its own boundary operation and not a permission flag.",
        )
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_INSERT),
            "Throwing from the pre-insert callback must abort before the INSERT, leaving no row.",
        )
    }

    @Test
    @DisplayName("create: the response is the raw persisted row, in the column the repository reported — api.clj:58")
    fun createReturnsThePersistedRowInTheColumnTheRepositoryReported() {
        fixture.repository.scriptedRow = BookmarkRow(
            id = ROW_ID,
            userId = USER_ID.toLong(),
            itemId = 3L,
            itemIdColumnName = BookmarkRowDto.COLLECTION_ID_COLUMN,
            createdAt = CREATED_AT,
            timestampStorage = TimestampStorage.ZONED,
        )

        val row = fixture.service.createBookmark(TargetKind.COLLECTION, 3L)

        assertEquals(ROW_ID, row.id, "The surrogate key is the database's, read back rather than predicted.")
        assertEquals(USER_ID.toLong(), row.userId, "The row carries the bookmarking user.")
        assertEquals(3L, row.collectionId, "The item id belongs in the column the repository wrote.")
        assertEquals(
            listOf<Long?>(null, null, null, null),
            otherItemIdMembersOf(row, TargetKind.COLLECTION),
            "The other four item-id members stay null, which is what keeps the response at four keys.",
        )
        assertEquals(
            CREATED_AT_RENDERED_UTC,
            row.createdAt,
            "A zoned column renders offset-bearing, matching the observed baseline exactly.",
        )
    }

    @TestFactory
    @DisplayName("create: each target's item id lands in its own physical column — api.clj:25-31")
    fun eachTargetPlacesItsItemIdInItsOwnColumn(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("a ${BookmarkTargets.wireNameOf(target)} item id lands in ${columnFor(target)}") {
                val local = Fixture()

                val row = local.service.createBookmark(target, 7L)

                assertEquals(
                    7L,
                    itemIdMemberOf(row, target),
                    "The item id must appear in the member named after ${columnFor(target)}.",
                )
                assertEquals(
                    List<Long?>(TargetKind.entries.size - 1) { null },
                    otherItemIdMembersOf(row, target),
                    "Exactly one item-id member is populated; the rest are dropped from the body.",
                )
            }
        }

    @Test
    @DisplayName("create: a naive timestamp column renders at UTC, with a Z — MySQL and MariaDB")
    fun aNaiveTimestampColumnRendersAtUtcWithAZuluOffset() {
        fixture.repository.scriptedRow =
            rowFor(TargetKind.CARD, 7L, USER_ID.toLong(), storage = TimestampStorage.NAIVE)

        val row = fixture.service.createBookmark(TargetKind.CARD, 7L)

        // The retained reader does NOT hand a bare LocalDateTime to the encoder on MySQL. It reads
        // the naive column as a LocalDateTime and then converts it with
        // `(t/with-offset-same-instant (t/offset-date-time t (t/zone-id)) (t/zone-offset 0))`
        // (src/metabase/app_db/jdbc_protocols.clj:128-136), so the encoder receives an
        // OffsetDateTime at offset 0 and `:iso-offset-date-time` renders it with a `Z`. An
        // offset-free rendering would be an observable REST-parity divergence on MySQL and MariaDB.
        assertEquals(
            CREATED_AT_RENDERED_UTC,
            row.createdAt,
            "MySQL's naive timestamp(6) is shifted to offset 0 by the retained reader, so the " +
                "rendering carries a zone — jdbc_protocols.clj:128-136.",
        )
        assertTrue(
            row.createdAt.endsWith("Z"),
            "The rendering must end in Z: that is what ISO_OFFSET_DATE_TIME emits at offset 0, and " +
                "it is the lexical form the differential suite compares.",
        )
    }

    @Test
    @DisplayName("create: a zoned column's non-UTC driver offset is rendered verbatim — H2 off UTC")
    fun aZonedColumnRendersTheDriverOffsetVerbatim() {
        // H2 declares created_at as TIMESTAMP WITH TIME ZONE and stores whatever offset was in force
        // when its LOCALTIMESTAMP default fired, so on a host two hours ahead of UTC the driver
        // reports +02:00. The retained reader asks for an OffsetDateTime
        // (src/metabase/app_db/jdbc_protocols.clj:138-140) and the encoder renders that offset as it
        // stands — it does not normalise to Z. Normalising here would change the response body on
        // every non-UTC instance.
        fixture.repository.scriptedRow = rowFor(
            TargetKind.CARD,
            7L,
            USER_ID.toLong(),
            storage = TimestampStorage.ZONED,
        ).copy(createdAtOffset = OFFSET_PLUS_TWO)

        val row = fixture.service.createBookmark(TargetKind.CARD, 7L)

        assertEquals(
            CREATED_AT_RENDERED_PLUS_TWO,
            row.createdAt,
            "The offset the driver reported is rendered verbatim, and the local time shifts with it.",
        )
        assertFalse(
            row.createdAt.endsWith("Z"),
            "A +02:00 reading must not be flattened to Z: that is the H2 divergence this asserts against.",
        )
    }

    @Test
    @DisplayName("create: a naive column ignores any offset it is handed and still renders at UTC")
    fun aNaiveColumnRendersAtUtcRegardlessOfAnyOffsetOnTheRow() {
        // Defensive, and it pins the rule rather than the implementation: on MySQL the retained
        // conversion fixes the rendered offset at 0 unconditionally (jdbc_protocols.clj:135), so no
        // value carried alongside the instant may move it. The repository already produces offset 0
        // for a naive column, so this can only fail if the rule is reintroduced as "use whatever the
        // row carries", which would be right for H2 and wrong for MySQL.
        fixture.repository.scriptedRow = rowFor(
            TargetKind.CARD,
            7L,
            USER_ID.toLong(),
            storage = TimestampStorage.NAIVE,
        ).copy(createdAtOffset = OFFSET_PLUS_TWO)

        val row = fixture.service.createBookmark(TargetKind.CARD, 7L)

        assertEquals(
            CREATED_AT_RENDERED_UTC,
            row.createdAt,
            "The naive branch's offset is fixed by the retained conversion, not taken from the row.",
        )
    }

    @Test
    @DisplayName("create: the already-validated target and id are passed through untouched — api.clj:50-52")
    fun createRevalidatesNeitherTheTargetNorTheId() {
        // Malli rejects a bad model or a non-positive id BEFORE the retained handler body runs, so no
        // permission check can precede validation and this method never sees an invalid argument. It
        // must therefore not invent a validation failure of its own for a value that is merely large.
        val largest = Int.MAX_VALUE.toLong()

        fixture.service.createBookmark(TargetKind.CARD, largest)

        assertEquals(
            listOf(CreateCall(TargetKind.CARD, largest, USER_ID.toLong())),
            fixture.repository.createCalls,
            "The resolved target and the validated id reach the repository exactly as supplied; " +
                "string-to-enum conversion and positivity are the controller's business.",
        )
    }

    @Test
    @DisplayName("create: an id beyond column range is NOT short-circuited, unlike delete")
    fun createDoesNotShortCircuitAnOutOfRangeIdTheWayDeleteDoes() {
        val beyondColumnRange = Int.MAX_VALUE.toLong() + 1L

        fixture.service.createBookmark(TargetKind.CARD, beyondColumnRange)

        assertEquals(
            listOf(CreateCall(TargetKind.CARD, beyondColumnRange, USER_ID.toLong())),
            fixture.repository.createCalls,
            "The asymmetry with deleteBookmark is deliberate: a delete that cannot match is 204 either " +
                "way, whereas a create must not silently succeed without a row — so the range decision " +
                "stays with the repository, which refuses rather than truncates.",
        )
    }

    @Test
    @DisplayName("create: an unbound principal fails before any check or statement")
    fun createWithNoBoundPrincipalFailsBeforeAnythingElse() {
        fixture.facade.scriptedUserId = null

        assertFailsWith<IllegalStateException> {
            fixture.service.createBookmark(TargetKind.CARD, 7L)
        }

        assertEquals(
            listOf(EVENT_CURRENT_USER_ID),
            fixture.journal.names(),
            "Identity is resolved first, so an unbound thread performs no permission check and issues " +
                "no statement. Behind the unchanged +auth wrapper this is unreachable in production.",
        )
    }

    // =============================================================================================
    // 2. The wire-string / target bijection — `Models` at `api.clj:14-17`, `lookup` at `:25-31`
    //
    // The enum members are upper-cased while the URL segment and the stored `bookmark_ordering.type`
    // value are lowercase, so this mapping is what makes a `{model}` path segment resolvable at all.
    // =============================================================================================

    @TestFactory
    @DisplayName("bijection: each of the five wire names resolves to its target — api.clj:25-31")
    fun eachWireNameResolvesToItsTarget(): List<DynamicTest> = listOf(
        "card" to TargetKind.CARD,
        "dashboard" to TargetKind.DASHBOARD,
        "collection" to TargetKind.COLLECTION,
        "document" to TargetKind.DOCUMENT,
        "exploration" to TargetKind.EXPLORATION,
    ).map { (wireName, target) ->
        // Written as literals on purpose: this is the one place the five accepted strings are stated
        // independently of the production mapping, so a rename there fails here instead of silently
        // agreeing with itself.
        DynamicTest.dynamicTest("$wireName -> $target") {
            assertEquals(
                target,
                BookmarkTargets.targetKindFor(wireName),
                "The lowercase segment must resolve to its target; the default enum converter would " +
                    "not, which is why the bijection exists.",
            )
            assertEquals(
                wireName,
                BookmarkTargets.wireNameOf(target),
                "And the reverse direction must agree, or the OpenAPI enum and the stored ordering " +
                    "type would disagree with the accepted path segment.",
            )
        }
    }

    @TestFactory
    @DisplayName("bijection: every target round-trips through its wire name")
    fun everyTargetRoundTripsThroughItsWireName(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("$target round-trips") {
                assertSame(
                    target,
                    BookmarkTargets.targetKindFor(BookmarkTargets.wireNameOf(target)),
                    "Derived from the enum's own entries, so a sixth member is swept here too rather " +
                        "than being skipped.",
                )
            }
        }

    @Test
    @DisplayName("bijection: the wire names are the five Models values in source order — api.clj:14-17")
    fun theWireNamesAreTheFiveModelsInSourceOrder() {
        assertEquals(
            listOf("card", "dashboard", "collection", "document", "exploration"),
            BookmarkTargets.WIRE_NAMES,
            "The order is observable: it is the order the OpenAPI model enum renders in, and it is " +
                "the key order of the retained lookup map.",
        )
        assertEquals(
            BookmarkTargets.WIRE_NAMES,
            BookmarkOrderingDto.ACCEPTED_TYPES.toList(),
            "The request-validation vocabulary must name the same five types in the same order; the " +
                "service object asserts this at initialization and this pins it independently.",
        )
    }

    @TestFactory
    @DisplayName("bijection: an unrecognised model resolves to null, exactly and without case folding")
    fun unrecognisedModelsResolveToNull(): List<DynamicTest> = listOf(
        "snippet",
        "CARD",
        "Card",
        "",
        "table",
        "cards",
        " card",
        "card ",
    ).map { candidate ->
        DynamicTest.dynamicTest("'$candidate' resolves to null") {
            // 'table' is one of the ten BOOKMARK_TYPES the frontend declares while the backend enum
            // has five. The backend enum is the authority: it is not widened here, and no frontend
            // file is modified.
            assertNull(
                BookmarkTargets.targetKindFor(candidate),
                "Matching is exact — no trimming and no case folding — because the retained Models " +
                    "enum is exact. Null rather than a throw, because the caller owns the 400 body.",
            )
        }
    }

    @Test
    @DisplayName("bijection: the target vocabulary is exactly five members, and they are distinct")
    fun theTargetVocabularyIsExactlyFiveMembers() {
        assertEquals(
            5,
            TargetKind.entries.size,
            "A sixth bookmark type is a contract change: a new table, a new item-id column, a new " +
                "OpenAPI enum value and a new union branch. It must fail here rather than arrive quietly.",
        )
        assertEquals(
            TargetKind.entries.size,
            BookmarkTargets.WIRE_NAMES.size,
            "Every target must have a wire name.",
        )
        assertEquals(
            TargetKind.entries.size,
            BookmarkTargets.WIRE_NAMES.toSet().size,
            "And no two targets may share one, or the mapping would not be a bijection.",
        )
    }

    @TestFactory
    @DisplayName("bijection: the physical item-id columns agree with the wire vocabulary — api.clj:25-31")
    fun theItemIdColumnsAgreeWithTheWireVocabulary(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("${BookmarkTargets.wireNameOf(target)} -> ${columnFor(target)}") {
                assertEquals(
                    BookmarkTargets.wireNameOf(target) + "_id",
                    BookmarkRowDto.ITEM_ID_COLUMNS[target.ordinal],
                    "Both lists are read from the same retained lookup map, so their orders must " +
                        "agree — which is the invariant the fixtures in this file rest on.",
                )
            }
        }

    // =============================================================================================
    // 3. `GET /api/bookmark` — `api.clj:37-42`, whose entire body is
    //    `(bookmark/bookmarks-for-user api/*current-user-id*)`
    // =============================================================================================

    @Test
    @DisplayName("list: the resolved principal is what the union query is asked about — api.clj:42")
    fun listAsksTheUnionQueryAboutTheResolvedPrincipal() {
        fixture.facade.scriptedUserId = OTHER_USER_ID

        fixture.service.listBookmarks()

        assertEquals(
            listOf(OTHER_USER_ID),
            fixture.unionQuery.userIds,
            "The list is scoped by the caller's own id and by nothing else — that scoping IS the " +
                "endpoint's entire authorization story.",
        )
        assertEquals(
            listOf(EVENT_CURRENT_USER_ID, EVENT_LIST_QUERY),
            fixture.journal.names(),
            "Identity, then one query. Nothing in between.",
        )
    }

    @Test
    @DisplayName("list: no per-item permission check of any kind — api.clj:37-42, AAP C-7 fidelity wins")
    fun listPerformsNoPermissionCheckAtAll() {
        fixture.unionQuery.rows = listOf(
            listRow("card", 7L, "Test Card", BookmarksUnionQuery.ALIAS_CARD_NAME),
            listRow("collection", 3L, "Test Collection", BookmarksUnionQuery.ALIAS_COLLECTION_NAME),
        )

        fixture.service.listBookmarks()

        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_READ),
            "The request asked for enforcement on read; the retained endpoint has none. Adding one " +
                "would change observable behaviour and break the parity gates.",
        )
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_WRITE),
            "And no write check either.",
        )
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
            "Content validation belongs to the collection create path alone.",
        )
    }

    @Test
    @DisplayName("list: every row is normalized and the query's order survives — models/bookmark.clj:172-178")
    fun listNormalizesEveryRowAndPreservesTheQueryOrder() {
        // Deliberately neither alphabetical nor in enum order: the ORDER BY is authoritative and its
        // NULL position differs by engine on purpose, so re-sorting in Kotlin would destroy the
        // per-engine order the golden-dataset gate asserts as expected.
        fixture.unionQuery.rows = listOf(
            listRow("document", 9L, "Test Document", BookmarksUnionQuery.ALIAS_DOCUMENT_NAME),
            listRow("card", 7L, "Test Card", BookmarksUnionQuery.ALIAS_CARD_NAME),
            listRow("collection", 3L, "Test Collection", BookmarksUnionQuery.ALIAS_COLLECTION_NAME),
        )

        val results = fixture.service.listBookmarks()

        assertEquals(
            listOf("document-9", "card-7", "collection-3"),
            results.map { it.id },
            "One result per row, in the query's order, each carrying the compound '<type>-<item_id>' " +
                "identifier the real normalizer builds.",
        )
        assertEquals(
            listOf("Test Document", "Test Card", "Test Collection"),
            results.map { it.name },
            "And each row's own name survives the type-shadowing removal.",
        )
        assertEquals(
            listOf(9L, 7L, 3L),
            results.map { it.itemId },
            "The item ids are carried through unchanged.",
        )
    }

    @Test
    @DisplayName("list: no rows yields an empty list and never null — GET / must serialize []")
    fun listOfNoRowsIsAnEmptyList() {
        val results = fixture.service.listBookmarks()

        assertTrue(
            results.isEmpty(),
            "A user with no bookmarks gets [], not null and not an error.",
        )
        assertEquals(
            1,
            fixture.journal.countOf(EVENT_LIST_QUERY),
            "The query is still issued: emptiness is the database's answer, not a short circuit.",
        )
    }

    @Test
    @DisplayName("list: an unbound principal fails before the query is issued")
    fun listWithNoBoundPrincipalFailsBeforeTheQuery() {
        fixture.facade.scriptedUserId = null

        assertFailsWith<IllegalStateException> { fixture.service.listBookmarks() }

        assertTrue(
            fixture.unionQuery.userIds.isEmpty(),
            "Rather than querying for a null user — which the retained code would turn into a 500 — " +
                "this fails with a diagnostic, and issues nothing.",
        )
    }

    // =============================================================================================
    // 4. `DELETE /api/bookmark/{model}/{id}` — `api.clj:64-74`, which discards the delete's return
    //    value and answers `api/generic-204-no-content`, `{:status 204, :body nil}`
    //    (`api/common.clj:310-312`)
    // =============================================================================================

    @Test
    @DisplayName("delete: no permission check at all, not read and not write — api.clj:64-74, AAP C-7")
    fun deletePerformsNoPermissionCheckAtAll() {
        fixture.service.deleteBookmark(TargetKind.CARD, 7L)

        assertEquals(
            listOf(EVENT_CURRENT_USER_ID, EVENT_DELETE),
            fixture.journal.names(),
            "Identity, then one delete. There is deliberately no check here: the statement is scoped " +
                "by user_id, so a caller can only ever remove their own bookmark, and C-7 resolves the " +
                "request's MUST-preserve wording in favour of reproducing that exactly.",
        )
    }

    @Test
    @DisplayName("delete: the statement is scoped by user and item — api.clj:71-73")
    fun deleteIsScopedByUserAndItem() {
        fixture.facade.scriptedUserId = OTHER_USER_ID

        fixture.service.deleteBookmark(TargetKind.DASHBOARD, 12L)

        assertEquals(
            listOf(DeleteCall(TargetKind.DASHBOARD, 12L, OTHER_USER_ID.toLong())),
            fixture.repository.deleteCalls,
            "Both predicates are the retained ones: the caller's own id, and the item-id column.",
        )
    }

    @TestFactory
    @DisplayName("delete: the row count is ignored — 204 whether or not a row matched")
    fun deleteBehavesIdenticallyWhateverTheRowCount(): List<DynamicTest> =
        listOf(0, 1, 2).map { rowCount ->
            DynamicTest.dynamicTest("$rowCount row(s) reported deleted") {
                val local = Fixture().apply { repository.deletedRowCount = rowCount }

                local.service.deleteBookmark(TargetKind.CARD, 7L)

                assertEquals(
                    listOf(DeleteCall(TargetKind.CARD, 7L, USER_ID.toLong())),
                    local.repository.deleteCalls,
                    "One statement, whatever it removed.",
                )
                assertEquals(
                    listOf(EVENT_CURRENT_USER_ID, EVENT_DELETE),
                    local.journal.names(),
                    "No branch on the count: a 404-on-zero-rows arm would change the contract for a " +
                        "caller deleting an absent bookmark, and the retained suite deletes freely.",
                )
            }
        }

    @TestFactory
    @DisplayName("delete: every target deletes from its own bookmark table")
    fun deleteUsesTheRequestedTargetForEveryBookmarkType(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("${BookmarkTargets.wireNameOf(target)} bookmark") {
                val local = Fixture()

                local.service.deleteBookmark(target, 7L)

                assertEquals(
                    listOf(DeleteCall(target, 7L, USER_ID.toLong())),
                    local.repository.deleteCalls,
                    "The target selects the table and its item-id column ${columnFor(target)}; " +
                        "choosing the column is the repository's job and the target is what it gets.",
                )
            }
        }

    @Test
    @DisplayName("delete: an id beyond 32-bit column range issues no statement and still succeeds")
    fun deleteOfAnIdBeyondColumnRangeIssuesNoStatement() {
        // ms/PositiveInt admits a value wider than the 32-bit integer every item-id column is, so the
        // retained delete compares it, matches nothing and answers 204. Not issuing the statement is
        // observably identical, and it is what keeps a silent narrowing from wrapping onto a
        // different — perfectly valid — bookmark of the same caller.
        fixture.service.deleteBookmark(TargetKind.CARD, Int.MAX_VALUE.toLong() + 1L)

        assertTrue(
            fixture.repository.deleteCalls.isEmpty(),
            "No statement is issued for a value no column could hold.",
        )
        assertEquals(
            listOf(EVENT_CURRENT_USER_ID),
            fixture.journal.names(),
            "And nothing else happens either: the endpoint still answers 204.",
        )
    }

    @Test
    @DisplayName("delete: the largest representable id is still issued — the boundary is inclusive")
    fun deleteOfTheLargestRepresentableIdIsStillIssued() {
        val largest = Int.MAX_VALUE.toLong()

        fixture.service.deleteBookmark(TargetKind.CARD, largest)

        assertEquals(
            listOf(DeleteCall(TargetKind.CARD, largest, USER_ID.toLong())),
            fixture.repository.deleteCalls,
            "An id the column can hold must still be deleted; an off-by-one here would silently stop " +
                "deleting a real bookmark.",
        )
    }

    @Test
    @DisplayName("delete: an unbound principal fails before the statement")
    fun deleteWithNoBoundPrincipalFailsBeforeTheStatement() {
        fixture.facade.scriptedUserId = null

        assertFailsWith<IllegalStateException> {
            fixture.service.deleteBookmark(TargetKind.CARD, 7L)
        }

        assertTrue(
            fixture.repository.deleteCalls.isEmpty(),
            "A delete scoped by a null user would be a delete scoped by nothing.",
        )
    }

    // =============================================================================================
    // 5. `PUT /api/bookmark/ordering` — `api.clj:80-87`, whose body is `save-ordering!`
    //    (`models/bookmark.clj:180-187`):
    //
    //      (t2/delete! :model/BookmarkOrdering :user_id user-id)
    //      (t2/insert! :model/BookmarkOrdering (->> orderings
    //                                               (map #(select-keys % [:type :item_id]))
    //                                               (map-indexed #(assoc %2 :user_id user-id
    //                                                                       :ordering %1))))
    // =============================================================================================

    @Test
    @DisplayName("ordering: the caller's order is passed through verbatim — models/bookmark.clj:185-187")
    fun theCallersOrderIsPassedThroughVerbatim() {
        // Neither alphabetical nor in enum order, so a sort would be visible.
        fixture.service.saveOrdering(
            listOf(
                ordering("document", 9L),
                ordering("card", 7L),
                ordering("collection", 3L),
            ),
        )

        assertEquals(
            listOf(
                BookmarkOrderingEntry("document", 9L),
                BookmarkOrderingEntry("card", 7L),
                BookmarkOrderingEntry("collection", 3L),
            ),
            fixture.orderingRepository.calls.single().orderings,
            "select-keys then map-indexed neither sorts nor reorders, so the list arrives exactly as " +
                "the caller sent it — and the position IS the ordering value, zero-based.",
        )
    }

    @Test
    @DisplayName("ordering: position in the received list is the ordering value, zero-based — :187")
    fun positionInTheReceivedListIsTheOrderingValue() {
        val supplied = listOf(
            ordering("dashboard", 12L),
            ordering("card", 7L),
            ordering("exploration", 5L),
        )

        fixture.service.saveOrdering(supplied)

        val delivered = fixture.orderingRepository.calls.single().orderings
        supplied.forEachIndexed { index, element ->
            assertEquals(
                element.validatedType,
                delivered[index].type,
                "The element at index $index must still be at index $index, because map-indexed " +
                    "derives `ordering` from position — a property of the list, not of the element.",
            )
            assertEquals(
                element.validatedItemId,
                delivered[index].itemId,
                "And it must still carry its own item id.",
            )
        }
    }

    @Test
    @DisplayName("ordering: neither de-duplicated nor sorted, so the unique constraint still decides")
    fun theOrderingIsNeitherDeduplicatedNorSorted() {
        fixture.service.saveOrdering(
            listOf(
                ordering("card", 7L),
                ordering("dashboard", 12L),
                ordering("card", 7L),
                ordering("card", 1L),
            ),
        )

        assertEquals(
            listOf(
                BookmarkOrderingEntry("card", 7L),
                BookmarkOrderingEntry("dashboard", 12L),
                BookmarkOrderingEntry("card", 7L),
                BookmarkOrderingEntry("card", 1L),
            ),
            fixture.orderingRepository.calls.single().orderings,
            "The duplicated pair must still reach the database so that " +
                "unique_bookmark_user_id_type_item_id rejects it exactly as it does today. Quietly " +
                "de-duplicating would turn a failure into a success, which is a behaviour change.",
        )
    }

    @Test
    @DisplayName("ordering: only type and item_id reach the repository — select-keys at :186")
    fun onlyTypeAndItemIdReachTheRepository() {
        fixture.service.saveOrdering(listOf(ordering("card", 7L)))

        assertEquals(
            BookmarkOrderingEntry(type = "card", itemId = 7L),
            fixture.orderingRepository.calls.single().orderings.single(),
            "The projection is structural: the repository's element type cannot carry a third value, " +
                "which is how select-keys' silent discarding of an extra client key is reproduced.",
        )
    }

    @Test
    @DisplayName(
        "ordering: exactly one delegated call — the delete/insert split stays the repository's, " +
            "and stays non-atomic"
    )
    fun theOrderingReplacementIsOneDelegatedCallAndIsDeliberatelyNotWrapped() {
        // AAP §0.7.2: the delete commits, then the insert commits, in two separate transactions,
        // reproducing the baseline including its concurrency weakness — an earlier proposal to wrap
        // the pair atomically is explicitly WITHDRAWN. That split lives inside the repository's
        // Exposed implementation, behind this one method, and is asserted against a live engine in
        // :module-verification, which is the only place two commits are observable. This service's
        // whole obligation is to make exactly one call and not to improve on it: no second call, no
        // surrounding scope, nothing interleaved.
        fixture.service.saveOrdering(listOf(ordering("card", 7L), ordering("dashboard", 12L)))

        assertEquals(
            listOf(EVENT_CURRENT_USER_ID, EVENT_REPLACE_ORDERING),
            fixture.journal.names(),
            "One identity resolution and one delegated replacement, with nothing between them and " +
                "nothing after.",
        )
        assertEquals(
            1,
            fixture.orderingRepository.calls.size,
            "Exactly one call: splitting the replacement here, or retrying it, would change the " +
                "observable behaviour under concurrency, which is precisely what must not change.",
        )
    }

    @Test
    @DisplayName("ordering: an empty list still delegates, so the delete still happens — api.clj:19-23")
    fun anEmptyOrderingStillDelegatesSoTheDeleteStillHappens() {
        fixture.service.saveOrdering(emptyList())

        val call = fixture.orderingRepository.calls.single()
        assertTrue(
            call.orderings.isEmpty(),
            "The empty list is carried through, which is what tells the repository to delete and " +
                "insert nothing.",
        )
        assertEquals(
            USER_ID.toLong(),
            call.userId,
            "Still scoped to the caller.",
        )
        // A short circuit here would leave the previous ordering in place, which is a different
        // observable result: the retained code removes every ordering row and answers 204.
    }

    @Test
    @DisplayName("ordering: the resolved principal scopes the replacement — :184-187")
    fun theResolvedPrincipalScopesTheReplacement() {
        fixture.facade.scriptedUserId = OTHER_USER_ID

        fixture.service.saveOrdering(listOf(ordering("card", 7L)))

        assertEquals(
            OTHER_USER_ID.toLong(),
            fixture.orderingRepository.calls.single().userId,
            "user_id scopes both statements, so it is the sole reason one user's ordering cannot " +
                "touch another's.",
        )
    }

    @Test
    @DisplayName("ordering: no permission check of any kind — api.clj:80-87")
    fun orderingPerformsNoPermissionCheckAtAll() {
        fixture.service.saveOrdering(listOf(ordering("card", 7L), ordering("collection", 3L)))

        assertEquals(0, fixture.journal.countOf(EVENT_CHECK_READ), "No read check on the ordering path.")
        assertEquals(0, fixture.journal.countOf(EVENT_CHECK_WRITE), "And no write check.")
        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
            "A collection element in the ordering is not a collection bookmark being created, so no " +
                "content validation applies.",
        )
    }

    @Test
    @DisplayName("ordering: an unbound principal fails before the replacement is delegated")
    fun orderingWithNoBoundPrincipalFailsBeforeDelegating() {
        fixture.facade.scriptedUserId = null

        assertFailsWith<IllegalStateException> {
            fixture.service.saveOrdering(listOf(ordering("card", 7L)))
        }

        assertTrue(
            fixture.orderingRepository.calls.isEmpty(),
            "Nothing is delegated, so the non-atomic delete cannot run for an unknown user and leave " +
                "somebody's ordering removed.",
        )
    }

    // =============================================================================================
    // 6. The guarantee that keeps `checkWrite` dead — AAP §0.9.3 C-7
    // =============================================================================================

    @Test
    @DisplayName("boundary: no operation ever calls checkWrite — it exists for the interface, not for a caller")
    fun noOperationEverCallsCheckWrite() {
        // checkWrite is on the boundary so that the interface matches the request's Interop Boundary
        // clause, and it is exercised by the boundary's own parity matrix. No endpoint calls it: the
        // retained code invokes can-write? nowhere on this path, and a read-only user with collection
        // read permission is asserted to be able to create a bookmark. Calling it here would be a
        // behaviour change and would break the parity gates, so this test is the cheapest possible
        // guard against someone "completing" the enforcement.
        fixture.service.listBookmarks()
        fixture.service.createBookmark(TargetKind.CARD, 7L)
        fixture.service.createBookmark(TargetKind.COLLECTION, 3L)
        fixture.service.deleteBookmark(TargetKind.DASHBOARD, 12L)
        fixture.service.saveOrdering(listOf(ordering("card", 7L)))

        assertEquals(
            0,
            fixture.journal.countOf(EVENT_CHECK_WRITE),
            "All four operations, across representative targets, and not one write check.",
        )
        assertEquals(
            2,
            fixture.journal.countOf(EVENT_CHECK_READ),
            "Exactly one read check per create, and none for the list, the delete or the ordering.",
        )
        assertEquals(
            1,
            fixture.journal.countOf(EVENT_CHECK_ALLOWED_CONTENT),
            "And exactly one content check: the collection create, and nothing else.",
        )
    }

    // =============================================================================================
    // 7. The servlet response adapter's commit semantics
    // =============================================================================================
    //
    // Why here. `HostServletResponse` has no test class of its own: AAP §0.4.1 and §0.5.1 fix
    // `backend/bookmarks/src/test/kotlin/metabase/bookmarks/` at exactly four files, so a fifth cannot
    // be added, and the adapter is otherwise exercised only indirectly, through the dispatch cases in
    // `BookmarkControllerTest`. Indirect coverage cannot reach this behaviour at all: nothing in a
    // normal `/api/bookmark` dispatch commits the response, so the post-commit rule has no observable
    // effect there and would go unasserted whichever of the four files it was left to. These cases
    // therefore construct the adapter directly, commit it, and assert what a late mutation does.
    //
    // What they are not. They assert no status mapping, no JSON body, no header value the wire
    // contract fixes and no route -- all of which remain `BookmarkControllerTest`'s, and none of which
    // is reachable from here anyway, since no controller, converter or dispatcher is involved. The
    // subject is one invariant of one adapter: that every ordinary mutator honours `isCommitted`, and
    // that the one documented exception still does not.
    //
    // The invariant matters because the adapter stands in for a real container. A container that has
    // sent its status line and headers cannot take either back; the specification therefore has
    // `setStatus`, `setHeader`, `addHeader`, `setContentType` and `setCharacterEncoding` ignore a
    // post-commit call. An adapter that accepted them would let this module emit a status or a header
    // that production Jetty would have dropped -- a divergence visible only outside the tests, which is
    // the worst place for one.

    /**
     * A committed response ignores a later status.
     *
     * `capturedStatus` and `capturedHeaders()` are used throughout this section rather than
     * `toHostResponse()`, so that it names no type from the interop package beyond the four this file
     * already carries -- `HostResponse` is on the eight-type allow-list and would pass the gate, but
     * the claim in this file's own header that it names exactly four is worth keeping true.
     */
    @Test
    @DisplayName("servlet: setStatus after commit is ignored, silently")
    fun setStatusAfterCommitIsIgnored() {
        val response = HostServletResponse()
        response.setStatus(HTTP_NO_CONTENT)
        response.flushBuffer()

        assertTrue(response.isCommitted, "flushBuffer must commit; without that this case is vacuous.")
        response.setStatus(HTTP_SERVER_ERROR)

        assertEquals(
            HTTP_NO_CONTENT,
            response.capturedStatus,
            "A status set after the response was committed was accepted. A real container has already " +
                "sent the status line at that point and drops the call, so accepting it lets this " +
                "module emit a status production Jetty would not have emitted.",
        )
    }

    /**
     * A committed response ignores every header mutation, including a removal.
     *
     * The removal branch is asserted on its own because it is a different code path from the write --
     * `setHeader(name, null)` deletes rather than records -- and a guard placed only on the recording
     * path would leave a committed response silently losing a header.
     */
    @Test
    @DisplayName("servlet: setHeader and addHeader after commit are ignored, including a null-value removal")
    fun headerMutationsAfterCommitAreIgnored() {
        val response = HostServletResponse()
        response.setHeader(FIRST_HEADER, "first")
        response.addHeader(FIRST_HEADER, "second")
        response.flushBuffer()

        response.setHeader(FIRST_HEADER, "replaced")
        response.addHeader(FIRST_HEADER, "appended")
        response.setHeader(SECOND_HEADER, "new")
        response.setIntHeader(FIRST_HEADER, 7)
        response.addIntHeader(FIRST_HEADER, 8)
        response.setDateHeader(FIRST_HEADER, 0L)
        response.addDateHeader(FIRST_HEADER, 0L)
        response.setHeader(FIRST_HEADER, null)

        assertEquals(
            mapOf(FIRST_HEADER to listOf("first", "second")),
            response.capturedHeaders(),
            "The header map changed after the response was committed. Eight mutations were attempted " +
                "-- a replace, an append, a brand-new name, the four int and date arities that delegate " +
                "to the two guarded setters, and a null-value removal -- and every one of them must be " +
                "a no-op once the headers have notionally gone out.",
        )
    }

    /**
     * A committed response ignores the content type, whichever of its two spellings is used.
     *
     * Spring writes the content type through `setContentType` or through `setHeader` depending on the
     * message converter, so the two spellings have to agree after a commit as well as before one.
     */
    @Test
    @DisplayName("servlet: the content type after commit is ignored through both spellings")
    fun contentTypeAfterCommitIsIgnoredThroughBothSpellings() {
        val response = HostServletResponse()
        response.contentType = HostServletResponse.JSON_CONTENT_TYPE
        response.flushBuffer()

        response.contentType = HostServletResponse.TEXT_PLAIN_CONTENT_TYPE
        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            response.capturedHeaders()[HostServletResponse.CONTENT_TYPE_HEADER],
            "setContentType was honoured after the commit.",
        )

        response.setHeader(HostServletResponse.CONTENT_TYPE_HEADER, HostServletResponse.TEXT_PLAIN_CONTENT_TYPE)
        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            response.capturedHeaders()[HostServletResponse.CONTENT_TYPE_HEADER],
            "setHeader routed the content type past the commit guard. The two spellings of one " +
                "operation must not disagree: a converter that happens to use the header form would " +
                "otherwise relabel a body whose bytes are already encoded.",
        )
    }

    /**
     * Before a commit, every one of those mutations still applies.
     *
     * The anti-vacuity half. Without it a guard that ignored the call unconditionally -- or an adapter
     * that had stopped recording headers at all -- would satisfy all three cases above.
     */
    @Test
    @DisplayName("servlet: before commit, the same mutations all take effect")
    fun mutationsBeforeCommitAllTakeEffect() {
        val response = HostServletResponse()
        response.setStatus(HTTP_NO_CONTENT)
        response.setHeader(FIRST_HEADER, "first")
        response.addHeader(FIRST_HEADER, "second")
        response.setHeader(SECOND_HEADER, "kept")

        response.setStatus(HTTP_SERVER_ERROR)
        response.setHeader(FIRST_HEADER, "replaced")
        response.addHeader(FIRST_HEADER, "appended")

        assertFalse(response.isCommitted, "Nothing above commits the response; if it did, this case would invert.")
        assertEquals(
            HTTP_SERVER_ERROR,
            response.capturedStatus,
            "An uncommitted response must accept a later status.",
        )
        assertEquals(
            mapOf(FIRST_HEADER to listOf("replaced", "appended"), SECOND_HEADER to listOf("kept")),
            response.capturedHeaders(),
            "An uncommitted response must accept a replace and an append, and must leave an unrelated " +
                "header alone.",
        )

        response.setHeader(FIRST_HEADER, null)
        assertEquals(
            mapOf(SECOND_HEADER to listOf("kept")),
            response.capturedHeaders(),
            "An uncommitted response must honour a null-value removal.",
        )
    }

    /**
     * `sendError` still writes through the guard, which is the one deliberate exception.
     *
     * The adapter documents why: this buffer never commits itself, so a post-commit `sendError` can
     * only follow an explicit flush, and refusing it — or silently dropping half of it — would replace
     * a reportable status with a stale one inside the dispatcher. Its three effects are indivisible, so
     * the status, the discarded body and the `text/plain` label must all land. This case is what stops
     * the commit guard from being "tidied" onto that path: routing the header through the guarded
     * primitive would leave the status and body replaced and the label silently missing.
     */
    @Test
    @DisplayName("servlet: sendError after commit still sets status, body and content type together")
    fun sendErrorAfterCommitStillAppliesAllThreeEffects() {
        val response = HostServletResponse()
        response.contentType = HostServletResponse.JSON_CONTENT_TYPE
        response.writer.write("{\"stale\":true}")
        response.flushBuffer()

        assertTrue(response.isCommitted, "flushBuffer must commit; without that this case proves nothing.")
        response.sendError(HTTP_NOT_FOUND, "Not found.")

        assertEquals(
            HTTP_NOT_FOUND,
            response.capturedStatus,
            "sendError must set the status even after a commit; the adapter writes the field directly " +
                "for exactly this reason.",
        )
        assertEquals(
            listOf(HostServletResponse.TEXT_PLAIN_CONTENT_TYPE),
            response.capturedHeaders()[HostServletResponse.CONTENT_TYPE_HEADER],
            "sendError replaced the status and the body but not the label on them. Its three effects " +
                "are one indivisible act: the content type must go through the unguarded primitive.",
        )
        assertTrue(
            response.wroteBody,
            "sendError with a message must leave a body; an empty one would make the label meaningless.",
        )
    }


    // =============================================================================================
    // 8. The integrity-violation classification behind the create path's duplicate translation
    //    — QA finding F9-1
    // =============================================================================================
    //
    // What is under test. `SqlIntegrityViolations.isIntegrityConstraintViolation` is the first of the
    // two gates `BookmarkRepository.create` applies when its INSERT fails: only a failure the database
    // reports as an integrity-constraint violation is a candidate for translation into
    // `BookmarkCreateOutcome.AlreadyExists`, and the second gate — a re-probe finding the caller's own
    // row — then decides. So a predicate that is too eager turns an unrelated database failure into
    // `400 "Bookmark already exists"`, and one that is too strict leaves the concurrent duplicate as
    // the `500` F9-1 reported. Both directions are asserted below, in that order.
    //
    // Why exceptions are hand-built rather than provoked. No driver, connection pool or engine exists
    // on this task's classpath and the build cannot acquire one, so the states below are stated as the
    // literals the three engines actually report, each measured rather than assumed: H2 2.1.214 raises
    // `JdbcSQLIntegrityConstraintViolationException` with SQLSTATE and error code 23505 for a unique
    // index violation (observed both for an already-committed conflicting row and for one that was
    // uncommitted when the INSERT blocked); PostgreSQL raises `PSQLException` with 23505, which is NOT
    // a `SQLIntegrityConstraintViolationException`; MySQL and MariaDB report 23000 for a duplicate
    // entry. That measurement is what the wrapper, sibling and subclass cases below encode.

    /** SQLSTATE H2 and PostgreSQL report for a unique-index violation. */
    private val uniqueViolationState: String get() = "23505"

    /** SQLSTATE MySQL and MariaDB report for a duplicate entry. */
    private val mysqlIntegrityViolationState: String get() = "23000"

    /** A `SQLException` reporting [state], with no cause and no sibling. */
    private fun sqlFailure(state: String?, reason: String = "statement failed"): SQLException =
        SQLException(reason, state)

    @TestFactory
    @DisplayName("F9-1: every SQLSTATE in class 23 is an integrity violation, on all three engines")
    fun everyClass23StateIsRecognised(): List<DynamicTest> =
        listOf(
            uniqueViolationState to "H2 and PostgreSQL: unique index or primary key violation",
            mysqlIntegrityViolationState to "MySQL and MariaDB: duplicate entry",
            "23503" to "foreign key violation — a class-23 failure that is NOT this caller's duplicate",
            "23502" to "not-null violation",
            "23514" to "check violation",
        ).map { (state, why) ->
            DynamicTest.dynamicTest("SQLSTATE $state is class 23 ($why)") {
                assertTrue(
                    SqlIntegrityViolations.isIntegrityConstraintViolation(sqlFailure(state)),
                    "SQLSTATE $state is in the standard's integrity_constraint_violation class, so it " +
                        "must be recognised. Matching the two-character CLASS rather than a list of " +
                        "five-character codes is what makes one rule cover all three engines: a code " +
                        "list built from 23505 alone would silently miss MySQL's 23000. Recognition is " +
                        "not translation — the re-probe in BookmarkRepository.create is what decides " +
                        "whether a class-23 failure becomes the duplicate 400.",
                )
            }
        }

    @TestFactory
    @DisplayName("F9-1: no other SQLSTATE is an integrity violation, so the translation stays narrow")
    fun noOtherStateIsRecognised(): List<DynamicTest> =
        listOf(
            "42601" to "syntax error",
            "42S22" to "unknown column",
            "08006" to "connection failure",
            "40001" to "serialization failure",
            "90131" to "H2's concurrent-update failure, which is a lock outcome and not a constraint",
            "HYT00" to "lock wait timeout",
            "" to "an empty state, which asserts nothing about the failure",
            null to "no state at all",
        ).map { (state, why) ->
            DynamicTest.dynamicTest("SQLSTATE ${state ?: "<null>"} is not class 23 ($why)") {
                assertFalse(
                    SqlIntegrityViolations.isIntegrityConstraintViolation(sqlFailure(state)),
                    "SQLSTATE ${state ?: "<null>"} ($why) must NOT be treated as an integrity " +
                        "violation. Everything the predicate accepts is a candidate for becoming " +
                        "'Bookmark already exists', so a failure that says nothing about a constraint " +
                        "has to keep the response it has today.",
                )
            }
        }

    @Test
    @DisplayName("F9-1: a violation is found through a wrapper that reports no state of its own")
    fun aViolationIsFoundThroughItsWrapper() {
        // Exposed wraps a driver failure in `ExposedSQLException`, itself a SQLException, and a wrapper
        // is entitled to report a null or empty state. Only the chain walk finds the driver's own.
        val wrappedInASqlException = SQLException(sqlFailure(uniqueViolationState))
        assertTrue(
            SqlIntegrityViolations.isIntegrityConstraintViolation(wrappedInASqlException),
            "A SQLException wrapper carrying no state of its own must not hide the driver's 23505; " +
                "this is exactly the shape Exposed's own wrapper can take.",
        )

        val wrappedInARuntimeException = IllegalStateException(
            "statement failed",
            sqlFailure(uniqueViolationState),
        )
        assertTrue(
            SqlIntegrityViolations.isIntegrityConstraintViolation(wrappedInARuntimeException),
            "The chain is walked whatever the wrapper's type: the predicate names no framework type " +
                "for precisely this reason, so it holds for a failure raised anywhere between the DSL " +
                "and the driver.",
        )
    }

    @Test
    @DisplayName("F9-1: a violation is found on a nextException sibling as well as on a cause")
    fun aViolationIsFoundOnANextExceptionSibling() {
        val batchFailure = sqlFailure("00000", reason = "batch failed")
        batchFailure.setNextException(sqlFailure(uniqueViolationState, reason = "duplicate key"))

        assertTrue(
            SqlIntegrityViolations.isIntegrityConstraintViolation(batchFailure),
            "A driver reports the failures of a batch on the nextException chain rather than on the " +
                "cause chain. Walking only causes would miss it and leave the concurrent duplicate a " +
                "500 on whichever driver reports it that way.",
        )
    }

    @Test
    @DisplayName("F9-1: the SQLIntegrityConstraintViolationException type answers only when there is no state")
    fun theSubclassIsASecondaryTestAndNeverOverridesAState() {
        assertTrue(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                SQLIntegrityConstraintViolationException("no state reported"),
            ),
            "A driver that raises the JDBC integrity-violation subclass without setting a state has " +
                "still said what the failure is. The subclass is the fallback for exactly that case — " +
                "and it cannot be the PRIMARY test, because PostgreSQL's PSQLException is not a " +
                "subclass of it at all.",
        )
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                SQLIntegrityConstraintViolationException("mislabelled", "42601"),
            ),
            "Where a state is present it decides, even against the type: the state is what the engine " +
                "documents and what the standard defines.",
        )
    }

    /**
     * A `SQLException` whose cause is itself.
     *
     * `Throwable.initCause(this)` is rejected by the JDK with `IllegalArgumentException:
     * Self-causation not permitted` -- measured, not assumed -- so a DIRECT cause self-loop can only
     * be built by overriding the accessor, which nothing forbids. That makes this the only faithful
     * way to assert the degenerate case, and the reason the class exists rather than a one-line
     * `initCause` call.
     */
    private class SelfCausedFailure(reason: String, state: String) : SQLException(reason, state) {
        override val cause: Throwable get() = this
    }

    @Test
    @DisplayName("F9-1: a cyclic cause chain terminates instead of spinning on the request thread")
    fun aCyclicCauseChainTerminates() {
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                SelfCausedFailure("cycle", "42601"),
            ),
            "An exception that reports itself as its own cause must be answered, not looped over. " +
                "The predicate runs on the request thread of a failed INSERT, so an unterminated " +
                "walk would hang a request rather than fail it.",
        )

        // A mutual cause cycle, which -- unlike direct self-causation -- the JDK does permit:
        // `second` is constructed with `first` as its cause, and `first` may then be given `second`.
        val first = SQLException("first", "42601")
        val second = SQLException("second", "42601", first)
        first.initCause(second)
        assertSame(
            second,
            first.cause,
            "The fixture itself has to be the cycle it claims to be, or the assertion below would " +
                "pass against a chain that simply ended.",
        )
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(second),
            "A mutual cycle must terminate too; identity tracking is what makes both cases finite.",
        )

        // `setNextException(this)` is accepted outright by the JDK, so a sibling self-loop needs no
        // subclass at all -- and it is the cheapest cycle a real driver could hand over.
        val cyclicSiblings = SQLException("head", "42601")
        cyclicSiblings.setNextException(cyclicSiblings)
        assertSame(
            cyclicSiblings,
            cyclicSiblings.nextException,
            "Same reason as above: the sibling chain must actually loop for the assertion to mean " +
                "anything.",
        )
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(cyclicSiblings),
            "The sibling chain can loop as well as the cause chain, and both are tracked in one " +
                "visited set.",
        )
    }

    @Test
    @DisplayName("F9-1: the chain walk is bounded, and the bound is exactly where it is documented")
    fun theChainWalkIsBoundedAtTheDocumentedDepth() {
        assertTrue(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                chainEndingInAViolation(SqlIntegrityViolations.MAX_CHAIN_DEPTH),
            ),
            "A chain of exactly MAX_CHAIN_DEPTH nodes whose last node is the violation must still be " +
                "recognised: the bound exists to stop a pathological chain, not to truncate a real one.",
        )
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                chainEndingInAViolation(SqlIntegrityViolations.MAX_CHAIN_DEPTH + 1),
            ),
            "One node beyond the bound the walk stops, and stopping means answering 'not a violation' " +
                "— which keeps the failure's current response rather than inventing a duplicate 400. " +
                "No real driver chain approaches this depth; the deepest observed is the driver's own " +
                "exception inside Exposed's wrapper.",
        )
    }

    /**
     * A cause chain of exactly [nodes] links whose deepest link is a unique violation.
     *
     * Built root-last so the violation is the final node the walk would reach, which is what makes the
     * boundary case above measure the bound rather than the construction.
     */
    private fun chainEndingInAViolation(nodes: Int): Throwable {
        require(nodes >= 1) { "A chain needs at least the violation itself." }
        var chain: Throwable = sqlFailure(uniqueViolationState, reason = "deepest link")
        repeat(nodes - 1) { index ->
            chain = IllegalStateException("wrapper ${nodes - 1 - index}", chain)
        }
        return chain
    }

    @Test
    @DisplayName("F9-1: a failure carrying no SQLException at all is not a violation")
    fun aFailureWithNoSqlExceptionIsNotAViolation() {
        assertFalse(
            SqlIntegrityViolations.isIntegrityConstraintViolation(
                IllegalStateException("the application database reported no generated key"),
            ),
            "The broken-invariant failures BookmarkRepository raises itself must not be mistaken for " +
                "a constraint violation, or a genuinely unreadable row would answer 400 instead of " +
                "surfacing.",
        )
    }

    @Test
    @DisplayName("F9-1: the classification constants are the documented ones")
    fun theClassificationConstantsAreTheDocumentedOnes() {
        assertEquals(
            "23",
            SqlIntegrityViolations.INTEGRITY_CONSTRAINT_VIOLATION_CLASS,
            "Class 23 is integrity_constraint_violation in the SQL standard, and the whole portability " +
                "argument rests on it: a narrower literal would recognise one engine's code and miss " +
                "another's.",
        )
        assertTrue(
            SqlIntegrityViolations.MAX_CHAIN_DEPTH > 0,
            "A non-positive bound would examine nothing and classify every failure as unrelated, " +
                "silently restoring the 500 F9-1 reported.",
        )
    }

}
