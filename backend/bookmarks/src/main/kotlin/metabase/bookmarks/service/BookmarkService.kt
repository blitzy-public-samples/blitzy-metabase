/*
 * backend/bookmarks/src/main/kotlin/metabase/bookmarks/service/BookmarkService.kt
 *
 * The orchestration layer of the ported `/api/bookmark` module: the four `defendpoint` bodies of
 * `src/metabase/bookmarks/api.clj` expressed as four methods, and nothing else.
 *
 * This is a FIDELITY PILOT (AAP §0.1). Success is that behaviour is *indistinguishable* from the
 * retained implementation, measured by a differential harness that runs both in one CI job, so an
 * "improvement" here is a gate failure rather than a contribution. Two of the behaviours reproduced
 * below are, by ordinary engineering standards, defects, and both are decided rather than overlooked:
 *
 *   - No permission check on the list or the delete path (AAP §0.9.3 C-7). The request asked for
 *     enforcement on create, read and delete; the retained code enforces on create only. C-7 resolves
 *     that as *fidelity wins*, because adding a check would change observable behaviour and break the
 *     parity gates. Adding one is a follow-on decision with its own approval, outside this pilot.
 *   - A non-atomic ordering replacement (AAP §0.7.2). The delete commits, then the insert commits, in
 *     two separate transactions, reproducing the baseline including its concurrency weakness. An
 *     earlier proposal to wrap the pair atomically is explicitly WITHDRAWN. That split is owned by
 *     `db/BookmarkOrderingRepository`; this class's part in it is to make exactly one call.
 *
 * Neither is a bug report and neither is an invitation to fix it here.
 *
 * ## What this file may touch
 *
 *   - Four interop types, and only four: `BoundaryFacade`, `TargetKind`, `AccessResult` and
 *     `ContentCheck`. The allow-list of the eight SPI types also carries `ModuleHandler`,
 *     `HostServices`, `HostRequest` and `HostResponse`; this file needs none of them. The gate is
 *     `:bookmarks:verifySeamBytecode`, which reads the constant pool of every compiled class and so
 *     catches an import, a fully-qualified reference, a type used only as a local and a method
 *     signature alike (AAP §0.2.4).
 *   - No reference to the retained runtime's own types, in code or in a string literal:
 *     `:bookmarks:verifySeamStringLiterals` scans source literals for a reflective equivalent, and the
 *     module's Gradle configurations exclude that runtime entirely, so one could not be compiled.
 *     Namespace and line citations therefore appear in comments, which is where they belong anyway.
 *   - No persistence type. "The service layer never touches the Exposed DSL" (AAP §0.4.5): every
 *     statement is issued by one of the three injected repositories.
 *   - No HTTP type. No `ResponseEntity`, no `HttpStatus`, no servlet type. Status *mapping* is
 *     `web/BookmarkExceptionHandler`'s job; the plain `Int` each exception below carries is a value,
 *     not a web dependency.
 *   - No `@Transactional`, anywhere. The Exposed Spring modules are unusable at these version pins, so
 *     there is no `PlatformTransactionManager` in the context at all (AAP §0.4.4) and the annotation
 *     would either fail context start-up or silently do nothing.
 *
 * ## Why one type from `metabase.bookmarks.db` arrives indirectly
 *
 * `TimestampStorage` is declared in `db/Dialect.kt` rather than in `db/BookmarkRepository.kt`, but it
 * is part of the repository's declared contract: it is a member of `BookmarkRow`, the type
 * `BookmarkRepository.create` returns, handed over expressly "for the caller that has to render
 * `createdAt` the way the retained stack renders it". Reading it is consuming the dependency's public
 * API, not reaching around it. See [BookmarkService.renderCreatedAt].
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that, and
 * AAP §0.8 and §0.11.2 record it independently -- so no rule governs this file and none is invented
 * here. What binds instead is the AAP, and the absence of rules is not licence to lower the bar:
 * constructor injection throughout, collaborators reached only through interfaces or pure classes, no
 * mutable static state, exhaustive `when` over every sealed type, and no status code, message or
 * enforcement that the baseline does not already produce.
 */

package metabase.bookmarks.service

import metabase.bookmarks.db.BookmarkCreateOutcome
import metabase.bookmarks.db.BookmarkOrderingEntry
import metabase.bookmarks.db.BookmarkOrderingRepository
import metabase.bookmarks.db.BookmarkRepository
import metabase.bookmarks.db.BookmarkRow
import metabase.bookmarks.db.BookmarksUnionQuery
import metabase.bookmarks.db.TimestampStorage
import metabase.bookmarks.web.dto.BookmarkOrderingDto
import metabase.bookmarks.web.dto.BookmarkResultDto
import metabase.bookmarks.web.dto.BookmarkRowDto
import metabase.compat.AccessResult
import metabase.compat.BoundaryFacade
import metabase.compat.ContentCheck
import metabase.compat.TargetKind
import org.springframework.stereotype.Service
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A refusal raised by [BookmarkService], carrying the HTTP status the retained endpoint answers.
 *
 * Sealed and declared here rather than in `web/`, because `web/BookmarkExceptionHandler` depends on
 * this package and the reverse would invert the layering. Sealed so that the advice can branch with an
 * exhaustive `when` and no default arm in which a future member could hide.
 *
 * ## Why two of the four carry no message of their own
 *
 * The 404 and 403 bodies are internationalised in the retained code -- `generic-404` is
 * `[404 (deferred-tru "Not found.")]` (`src/metabase/api/common.clj:264-265`) and `generic-403` is
 * `[403 (tru "You don''t have permissions to do that.")]` (`:282-283`) -- and Kotlin cannot call
 * `tru`. Guessing the English text here would hard-code a translation this side of the seam and
 * defeat the point. Those bodies are the web layer's responsibility, matched from the captured
 * differential baseline as AAP §0.10.2 requires.
 *
 * The other two messages are plain, un-internationalised string literals in the retained source and
 * are reproduced exactly: `"Bookmark already exists"` (`src/metabase/bookmarks/api.clj:57`) and the
 * collection content-validation text, which arrives verbatim from the boundary and is passed through
 * unaltered -- no re-casing, no re-wording, no prefix, no template
 * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:13-21,32`).
 *
 * @property status the HTTP status the retained endpoint answers for this condition.
 */
public sealed class BookmarkServiceException(
    public val status: Int,
    message: String?,
) : RuntimeException(message) {

    public companion object {

        /** Status of both 400 conditions: the duplicate, and the collection content rejection. */
        public const val STATUS_BAD_REQUEST: Int = 400

        /** Status of a target that exists but that the caller may not read. */
        public const val STATUS_FORBIDDEN: Int = 403

        /** Status of a target that does not exist. */
        public const val STATUS_NOT_FOUND: Int = 404

        /**
         * Verbatim from `src/metabase/bookmarks/api.clj:57`.
         *
         * Byte-for-byte, including capitalisation and the absence of a full stop: the differential
         * suite compares this body exactly, so it is not a message to be improved.
         */
        public const val MESSAGE_BOOKMARK_ALREADY_EXISTS: String = "Bookmark already exists"
    }
}

/**
 * The bookmarked target does not exist -- **404**.
 *
 * The first arm of `api/read-check`, which runs `check-404` *before* `check-403`
 * (`src/metabase/api/common.clj:333-353`). Carries no message: see [BookmarkServiceException].
 */
public class BookmarkTargetNotFoundException :
    BookmarkServiceException(STATUS_NOT_FOUND, null)

/**
 * The bookmarked target exists but the caller may not read it -- **403**.
 *
 * The second arm of `api/read-check`. Reached only after existence is established, which is why the
 * boundary's result is three-valued rather than boolean: a plain `false` for both outcomes would turn
 * every request for a non-existent card into a 403. Carries no message: see [BookmarkServiceException].
 */
public class BookmarkAccessDeniedException :
    BookmarkServiceException(STATUS_FORBIDDEN, null)

/**
 * This caller already has a bookmark for this target -- **400** `Bookmark already exists`.
 *
 * Ports `(api/check (not (t2/exists? …)) [400 "Bookmark already exists"])`
 * (`src/metabase/bookmarks/api.clj:55-57`). Applies to all five targets, not only collections.
 */
public class BookmarkAlreadyExistsException :
    BookmarkServiceException(STATUS_BAD_REQUEST, MESSAGE_BOOKMARK_ALREADY_EXISTS)

/**
 * The collection refuses this content -- **400**, with the boundary's own message.
 *
 * The translated form of the throw in the enterprise `check-allowed-content`
 * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:32`), whose human-readable text
 * is the exception *message* while its `ex-data` carries only `:status-code`. The boundary performs
 * that extraction and hands over [ContentCheck.Rejected]; this type transports the text and changes
 * nothing about it.
 *
 * @param message the rejection text, verbatim from the boundary.
 */
public class BookmarkContentRejectedException(message: String) :
    BookmarkServiceException(STATUS_BAD_REQUEST, message)

/**
 * The wire vocabulary of the bookmarks module: the bijection between a `{model}` path segment and a
 * [TargetKind].
 *
 * ## Why it exists at all
 *
 * [TargetKind]'s members are upper-cased (`CARD`, `DASHBOARD`, …) while the URL segment and the
 * persisted `bookmark_ordering.type` value are lowercase (`card`, `dashboard`, …). [TargetKind] is a
 * frozen interop type with no wire-name member -- deliberately, since wire-format parsing is not the
 * business of a type whose single job is to name an authorization target -- and Spring's default
 * `String`-to-enum converter uses `Enum.valueOf`, which would **not** map `"card"` to `CARD`. Without
 * this bijection every `POST` and `DELETE` under the prefix would fail to convert its path segment.
 *
 * ## Why it lives in this file
 *
 * AAP §0.4.1 fixes this module at 24 sources with exactly two in `service/`, so a dedicated file for
 * it would break a counted invariant. Its consumers are the web layer's path-segment converter and
 * `config/OpenApiDescriptors`, which should read the vocabulary from here rather than restate it:
 * duplicating it is how a sixth bookmark type gets half-added later.
 *
 * ## The five strings appear exactly once
 *
 * [wireNameOf] is an exhaustive `when` over [TargetKind], so the strings are written once and a sixth
 * enum member fails compilation here instead of silently falling through to a default. [WIRE_NAMES]
 * and the reverse index are both derived from it, which is what makes this a bijection by construction
 * rather than two tables that have to be kept in agreement.
 *
 * Source of truth: the keys of the private `lookup` map at `src/metabase/bookmarks/api.clj:25-31`,
 * whose order matches the `Models` schema at `:14-17`. That order is preserved here because it is
 * observable -- it is the order the OpenAPI `model` enum is rendered in.
 *
 * ## The vocabulary elsewhere in the module, and the guard below
 *
 * Two sibling files hold their own copy for their own purposes: `web/dto/BookmarkOrderingDto`
 * validates the request body against it, and `db/BookmarkTables` carries each table's `discriminator`.
 * This object cannot consume the persistence copy -- `BookmarkTable` is an Exposed type and this layer
 * may not reference one -- so the [init] block instead asserts agreement with the request-validation
 * copy. That converts the one divergence that would otherwise be silent (a `type` the request layer
 * accepts but the converter cannot resolve, or the reverse) into an immediate, loud failure at module
 * initialization, which is where AAP §0.4.4 wants a broken invariant to surface.
 */
public object BookmarkTargets {

    /**
     * The lowercase wire name of [target].
     *
     * Exhaustive by construction: no `else` arm, so extending [TargetKind] is a compile error here
     * rather than a runtime surprise downstream.
     */
    public fun wireNameOf(target: TargetKind): String = when (target) {
        TargetKind.CARD -> "card"
        TargetKind.DASHBOARD -> "dashboard"
        TargetKind.COLLECTION -> "collection"
        TargetKind.DOCUMENT -> "document"
        TargetKind.EXPLORATION -> "exploration"
    }

    /**
     * The five wire names in the order `src/metabase/bookmarks/api.clj:14-17` lists them.
     *
     * Immutable and insertion-ordered, so a consumer rendering it -- an OpenAPI enum, an error listing
     * the permitted values -- gets a stable order without sorting it.
     */
    public val WIRE_NAMES: List<String> = TargetKind.entries.map(::wireNameOf)

    /** Reverse index, derived from [wireNameOf] so the two directions cannot disagree. */
    private val BY_WIRE_NAME: Map<String, TargetKind> = TargetKind.entries.associateBy(::wireNameOf)

    /**
     * The [TargetKind] named by [wireName], or `null` if it names none.
     *
     * `null` rather than a throw, and rather than a default member, because the *caller* owns the
     * error contract: an unrecognised `{model}` must answer 400 with the request layer's validation
     * body, matched from the captured baseline, and this object has no business inventing one.
     * Matching is exact -- no trimming, no case folding -- because the retained `Models` enum is exact.
     */
    public fun targetKindFor(wireName: String): TargetKind? = BY_WIRE_NAME[wireName]

    init {
        require(WIRE_NAMES == BookmarkOrderingDto.ACCEPTED_TYPES.toList()) {
            "Bookmark wire vocabulary disagrees with the request-validation vocabulary: " +
                "the target bijection is $WIRE_NAMES but the ordering request accepts " +
                "${BookmarkOrderingDto.ACCEPTED_TYPES.toList()}. One of the two was edited without " +
                "the other; they must name the same five types, in the same order."
        }
    }
}

/**
 * The four `/api/bookmark` operations.
 *
 * One method per retained `defendpoint` body, in the order the endpoints are declared in
 * `src/metabase/bookmarks/api.clj`: [listBookmarks] (`:37-42`), [createBookmark] (`:48-58`),
 * [deleteBookmark] (`:64-74`) and [saveOrdering] (`:80-87`). The class holds no state beyond its five
 * collaborators, opens nothing, caches nothing and logs nothing the baseline does not log -- which is
 * nothing at all. Its only side effects are its repository calls.
 *
 * ## Constructor injection, and why it is not merely a preference
 *
 * All five collaborators arrive through the constructor (AAP §0.4.5). Four of them are interfaces or
 * pure classes and none needs a database, a Spring context or a mocking library, which is what makes
 * `BookmarkServiceTest` writable at all: this module's test configuration declares only
 * `kotlin-test-junit5` and `spring-test`, so every double in that suite is a hand-written fake. A
 * field-injected or service-located collaborator here would make the orchestration untestable without
 * a live application, and the create path's *ordering* -- the single most easily broken thing in this
 * file -- is exactly what that suite exists to pin down.
 *
 * The class is not marked `open`: the Kotlin `spring` plugin opens `@Service` types for CGLIB, and
 * writing it by hand would say something different from what is meant.
 *
 * ## Synchronous dispatch is a contract, not an implementation detail
 *
 * Every facade call reads a thread-local dynamic binding established per request by
 * `bind-current-user` (`src/metabase/server/middleware/session.clj:385`), so **no work in this class
 * may leave the calling thread** (AAP §0.7.3): no executor, no thread pool, no `CompletableFuture`, no
 * coroutine, no parallel stream. The tempting place is the list mapping, which is an ordinary
 * sequential [List.map] for this reason. Handing a facade call to another thread does not fail, does
 * not throw and does not fail to compile -- it silently sees an unbound principal and answers as it
 * would for an anonymous caller, which is precisely the failure a unit test does not catch.
 *
 * @param facade the single interop boundary to the retained backend: identity, authorization and
 *   collection content validation. Never bypassed, and never second-guessed -- this class delegates
 *   whole decisions and replicates none of them (AAP §0.2.4).
 * @param bookmarkRepository the create and delete statements against the five bookmark tables.
 * @param orderingRepository the ordering replacement against `bookmark_ordering`.
 * @param unionQuery the five-branch list query.
 * @param normalizer the pure port of `normalize-bookmark-result`.
 */
@Service
public class BookmarkService(
    private val facade: BoundaryFacade,
    private val bookmarkRepository: BookmarkRepository,
    private val orderingRepository: BookmarkOrderingRepository,
    private val unionQuery: BookmarksUnionQuery,
    private val normalizer: BookmarkResultNormalizer,
) {

    /**
     * `GET /api/bookmark` -- every bookmark of the calling user.
     *
     * Ports the single call to `bookmarks-for-user` with the caller's `*current-user-id*`
     * (`src/metabase/bookmarks/api.clj:37-42`), which is the whole of that endpoint's body.
     *
     * ## Three things this deliberately does not do
     *
     *  - **No per-item permission check.** The request asked for enforcement on read; the retained
     *    endpoint has none -- the query is scoped by `user_id` and that is the entire authorization
     *    story. AAP §0.9.3 C-7 resolves this as *fidelity wins*.
     *  - **No re-sorting.** `ORDER BY bookmark_ordering.ordering, created_at DESC` is authoritative
     *    and its NULL position differs by engine on purpose (`:asc-nulls-last` on PostgreSQL and H2,
     *    plain `:asc` on MySQL -- `src/metabase/bookmarks/models/bookmark.clj:172-177`). Re-ordering
     *    in Kotlin would destroy the per-engine order the golden-dataset gate asserts as expected.
     *  - **No filtering, de-duplication or pagination.** Archived items are excluded by the SQL
     *    `WHERE` (`:163-166`), not here, and the endpoint returns the whole list.
     *
     * [List.map] is used rather than a set or a grouping so order survives, and rather than a
     * parallel or asynchronous mapping for the thread-affinity reason on the class.
     *
     * @return one normalized result per row, in the query's order. Empty when the user has none.
     * @throws IllegalStateException if no principal is bound -- see [requireCurrentUserId].
     */
    public fun listBookmarks(): List<BookmarkResultDto> {
        val userId = requireCurrentUserId()
        return unionQuery.bookmarksForUser(userId).map(normalizer::normalize)
    }

    /**
     * `POST /api/bookmark/{model}/{id}` -- bookmark a target for the calling user.
     *
     * Ports `src/metabase/bookmarks/api.clj:48-58` statement for statement. The order of the steps is
     * observable, because each failure is a different status code, so it is reproduced exactly
     * (AAP §0.9.1.1):
     *
     *  1. **Validation happens before this method is called.** `{model}` against the five-member enum
     *     and `{id}` as a positive integer are rejected with 400 by the Malli argument schema at
     *     `:50-52`, *before* the retained handler body runs; in the port that is the enum conversion
     *     and `jakarta.validation` at the controller boundary. This method therefore receives an
     *     already-validated target and a positive id and does not re-validate them into some other
     *     error. Consequently no permission check can precede validation, which is what the retained
     *     ordering requires.
     *  2. **The target is the item model, never the bookmark model** (`:53-54`): [TargetKind.CARD]
     *     denotes the card, not the bookmark row. Authorizing the bookmark row instead would
     *     authorize the caller against their own data and grant access to the item behind it.
     *  3. **Permission**, three-valued, via the boundary -- see [requireReadAccess].
     *  4. **Duplicate check**, then **5. collection content validation**, then **6. insert and
     *     read-back**, all inside one repository call and one transaction -- see below.
     *
     * ## Steps 4-6 are one call, and the hook is why
     *
     * `BookmarkRepository.create` performs the duplicate probe, then the supplied pre-insert
     * callback, then the insert, then the read-back, inside a single transaction. The content check is
     * passed *as that callback* rather than called inline beforehand, and that is not a stylistic
     * choice -- see [collectionContentGuard] for the ordering it preserves.
     *
     * ## A duplicate that arrives concurrently is the same duplicate
     *
     * The probe and the insert are two statements, so two simultaneous requests from the same user
     * for the same item can both pass the probe and the loser's insert then violates the table's
     * unique constraint. The repository translates exactly that conflict into
     * `BookmarkCreateOutcome.AlreadyExists`, so the `when` below raises the same
     * [BookmarkAlreadyExistsException] and the caller receives the same 400 body it receives
     * sequentially -- one deliberate, narrow parity correction, recorded on
     * `BookmarkRepository.create` with the reasoning and the QA finding (F9-1) that required it.
     * Nothing in this method distinguishes the two arrivals, and nothing should: the translation is
     * the repository's, and the observable contract is one duplicate response.
     *
     * ## The response is the raw inserted row
     *
     * `t2/insert-returning-instances!` returns the row it wrote (`:58`), and two frozen consumers read
     * it that way: the frontend takes `bookmark.id` off it to build a cache tag
     * (`frontend/src/metabase/api/bookmark.ts:30-35`), and the parity assertions read the item-id
     * column by its physical name (`test/metabase/bookmarks/api_test.clj:19,23,34,173,212`). This is
     * therefore a [BookmarkRowDto] and emphatically not a [BookmarkResultDto] -- a different shape,
     * belonging to a different endpoint.
     *
     * @param target the item to bookmark, already resolved from the validated `{model}` segment.
     * @param itemId the item's id, already validated as positive.
     * @return the persisted row: its database-assigned `id` and `created_at`, the user id, and the
     *   one item-id column that applies.
     * @throws BookmarkTargetNotFoundException 404 -- no such target.
     * @throws BookmarkAccessDeniedException 403 -- target exists, caller may not read it.
     * @throws BookmarkAlreadyExistsException 400 -- this caller already bookmarked it.
     * @throws BookmarkContentRejectedException 400 -- the collection refuses this content.
     * @throws IllegalStateException if no principal is bound -- see [requireCurrentUserId].
     */
    public fun createBookmark(target: TargetKind, itemId: Long): BookmarkRowDto {
        val userId = requireCurrentUserId()

        // Step 3 -- `(api/read-check item-model id)`, api.clj:54.
        requireReadAccess(target, itemId)

        // Steps 4, 5 and 6 -- the duplicate check of api.clj:55-57, then the collection content
        // hook, then the insert and read-back of api.clj:58.
        val outcome = bookmarkRepository.create(target, itemId, userId.toLong(), collectionContentGuard(target, itemId))

        return when (outcome) {
            BookmarkCreateOutcome.AlreadyExists -> throw BookmarkAlreadyExistsException()
            is BookmarkCreateOutcome.Created -> rowDtoOf(outcome.row)
        }
    }

    /**
     * `DELETE /api/bookmark/{model}/{id}` -- remove the calling user's bookmark, if there is one.
     *
     * Ports `src/metabase/bookmarks/api.clj:64-74`: one delete predicated on `user_id` and the
     * item-id column, then `api/generic-204-no-content`, which is `{:status 204, :body nil}`
     * (`src/metabase/api/common.clj:310-312`). The controller answers 204 with an empty body.
     *
     * ## No permission check, and the row count is ignored
     *
     * There is deliberately no check here -- not read, not write. The delete is scoped by `user_id`,
     * so a caller can only ever remove their own bookmark, and AAP §0.9.3 C-7 resolves the request's
     * MUST-preserve wording in favour of reproducing that exactly. The repository reports how many
     * rows it removed and this method discards it: the endpoint answers 204 whether or not a row
     * matched, and `test/metabase/bookmarks/api_test.clj:41-50` deletes and re-deletes freely. A
     * 404-on-zero-rows branch would change the contract for a caller deleting an absent bookmark.
     *
     * ## An id too large for the column deletes nothing, and must not wrap
     *
     * `ms/PositiveInt` is `[:int {:min 1}]` (`src/metabase/util/malli/schema.clj:138-144`), which
     * admits an integer beyond 32-bit range, while every item-id column is a 32-bit `integer`. In the
     * retained implementation such a value is simply compared against the column, matches nothing, and
     * the endpoint answers 204. This method reproduces that by not issuing the statement at all --
     * observably identical, since a 32-bit column cannot hold the value being sought, and the delete
     * is scoped to the caller either way.
     *
     * That is arithmetic about column width, not a replicated authorization rule, and it matters
     * precisely *because* this path has no permission check: a silent narrowing would wrap and could
     * delete a different, perfectly valid bookmark belonging to the caller. The repository rejects such
     * a value rather than truncating it, which is the same refusal to wrap; short-circuiting here keeps
     * the observable answer at 204, as the baseline has it.
     *
     * @param target which bookmark table to delete from.
     * @param itemId the bookmarked item's id.
     * @throws IllegalStateException if no principal is bound -- see [requireCurrentUserId].
     */
    public fun deleteBookmark(target: TargetKind, itemId: Long) {
        val userId = requireCurrentUserId()
        if (!isRepresentableAsItemIdColumn(itemId)) {
            return
        }
        bookmarkRepository.delete(target, itemId, userId.toLong())
    }

    /**
     * `PUT /api/bookmark/ordering` -- replace the calling user's bookmark ordering.
     *
     * Ports `src/metabase/bookmarks/api.clj:80-87`, whose body is `save-ordering!`
     * (`src/metabase/bookmarks/models/bookmark.clj:180-187`), then `api/generic-204-no-content`.
     *
     * ## One call, and the position is the ordering
     *
     * Each element is projected onto the repository's ordering row carrying only `type` and `item_id`,
     * mirroring `(select-keys % [:type :item_id])` (`:186`), which silently discards any extra key a
     * client sends -- reproduced structurally here, since [BookmarkOrderingEntry] cannot carry a third
     * value. The `ordering` column is the element's **zero-based position in the received list**,
     * assigned by `map-indexed` (`:187`) and by the repository here for the same reason: position is a
     * property of the list, not of the element. So the caller's order is passed through verbatim --
     * **not sorted, not de-duplicated, not reordered**. A duplicated element must still reach the
     * database, so that `unique_bookmark_user_id_type_item_id` rejects it exactly as it does today.
     *
     * The persisted `type` is the lowercase wire string, and it arrives already in that form: the
     * request body is validated against the five accepted strings at the controller boundary, and the
     * column stores that string. It is passed through rather than routed via [BookmarkTargets],
     * because resolving it to a [TargetKind] and rejecting an unresolvable value would *add*
     * validation the baseline does not perform -- the retained `save-ordering!` validates nothing, and
     * an unmatched string is stored today and simply joins to nothing. Case is nonetheless
     * load-bearing: the list query's three-way ordering join compares this column against the
     * lowercase literals the union branches project (`:157-160`), so an upper-cased value would not
     * raise, it would silently produce a correct list in the wrong order.
     *
     * ## An empty list is valid input and still performs the delete
     *
     * Malli's `[:sequential …]` accepts `{"orderings": []}` (`:84-85`), so today that removes every
     * ordering row for the user, inserts nothing and answers 204. There is therefore no empty-batch
     * short circuit here: skipping the call would leave the previous ordering in place, which is a
     * different observable result.
     *
     * ## Exactly one call, and no transaction
     *
     * The replacement is **non-atomic** by decision: the delete commits, then the insert commits, in
     * two separate transactions, reproducing the baseline including its concurrency weakness
     * (AAP §0.7.2, which withdraws an earlier proposal to wrap the pair). That split belongs entirely
     * to `BookmarkOrderingRepository`; this method's obligation is to make one call and not to improve
     * on it.
     *
     * @param orderings the caller's total ordering, in the order supplied. May be empty.
     * @throws IllegalStateException if no principal is bound -- see [requireCurrentUserId].
     */
    public fun saveOrdering(orderings: List<BookmarkOrderingDto>) {
        val userId = requireCurrentUserId()
        val entries = orderings.map { ordering ->
            BookmarkOrderingEntry(type = ordering.validatedType, itemId = ordering.validatedItemId)
        }
        orderingRepository.replaceOrdering(userId.toLong(), entries)
    }

    /**
     * The acting principal, read from the boundary on the calling thread.
     *
     * Equivalent to resolving `*current-user-id*` from `metabase.api.common`, which every one of the
     * four retained bodies reads. Behind the unchanged `+auth` wrapper an unauthenticated request
     * never reaches this module, so `null` is unreachable in production.
     *
     * If it is `null` regardless, this raises a plain [IllegalStateException] rather than inventing a
     * 401 or a 403, and rather than substituting a default user id. The retained code in that state
     * would pass `nil` into a `user_id NOT NULL` column and surface a 500; introducing a new status
     * code here would be a REST-parity regression, and substituting an id would attribute one user's
     * bookmark to another. The same class of failure, raised earlier and with a diagnostic.
     */
    private fun requireCurrentUserId(): Int =
        checkNotNull(facade.currentUserId()) {
            "No current user is bound on this thread. /api/bookmark is mounted behind the +auth " +
                "wrapper, so an authenticated principal is expected; a null principal here means " +
                "either that the module was dispatched off the request thread, which its facade " +
                "contract forbids, or that it was reached without the authentication wrapper."
        }

    /**
     * Ports `(api/read-check item-model id)` (`src/metabase/bookmarks/api.clj:54`) via the boundary.
     *
     * The result is three-valued because `api/read-check` runs `check-404` *before* `check-403`
     * (`src/metabase/api/common.clj:333-353`): a boolean would collapse "no such card" and "not
     * allowed" into one answer and turn every request for a non-existent target into a 403.
     *
     * The `when` is exhaustive with no `else`, so a future fourth [AccessResult] member is a
     * compilation error here rather than a silent fall-through that would grant access.
     *
     * This method decides nothing. It asks the boundary a whole question and maps the answer onto a
     * status. It must never resolve an item to its collection and check that instead:
     * `mi/can-read?` for a card alone routes through parent-collection inheritance,
     * collection-id-only read models, dashboard-internal cards, tenant scoping and sandboxing
     * (`src/metabase/permissions/core.clj:88-100`), and any Kotlin restatement of that would drift
     * into a permission bug (AAP §0.2.4).
     *
     * `checkRead` and not `checkWrite`: `test/metabase/bookmarks/api_test.clj:62-68` asserts that a
     * user with only collection-read permission may create a bookmark. `checkWrite` exists on the
     * boundary so the interface matches the request's Interop Boundary clause and is exercised by the
     * boundary's own parity matrix; no endpoint calls it, and calling it here would be a behaviour
     * change (AAP §0.9.3 C-7).
     */
    private fun requireReadAccess(target: TargetKind, itemId: Long) {
        when (facade.checkRead(target, itemId)) {
            AccessResult.NotFound -> throw BookmarkTargetNotFoundException()
            AccessResult.Denied -> throw BookmarkAccessDeniedException()
            AccessResult.Allowed -> Unit
        }
    }

    /**
     * The pre-insert callback handed to `BookmarkRepository.create`: the collection content check for
     * [TargetKind.COLLECTION], and a no-op for the other four targets.
     *
     * ## Why this is a callback and not a call
     *
     * This is the easiest thing in this file to get wrong, and the ordering it protects is observable.
     * In the retained code the check is not in the handler at all -- it is
     * `t2/define-before-insert` on `:model/CollectionBookmark`
     * (`src/metabase/bookmarks/models/bookmark.clj:189-191`), so it fires *inside* the insert and
     * therefore **after** the duplicate check at `src/metabase/bookmarks/api.clj:55-57`. Hoisting it
     * to an inline call before the repository would answer a content-validation 400 where the baseline
     * answers `Bookmark already exists`, for a request that is both a duplicate and content-invalid.
     * Exposed has no lifecycle hook, which is why the call is explicit -- but explicit must not become
     * *earlier*. The repository also does not invoke the callback on the already-exists path, which is
     * the same short circuit `api/check` performs before the insert is ever reached.
     *
     * Throwing from here aborts before the INSERT executes and leaves no row, matching the retained
     * behaviour where the raised value propagates out of `t2/insert-returning-instances!`.
     *
     * ## The argument, and what stays on the far side
     *
     * The argument is [itemId] itself: `bookmark.clj:190` passes `(:collection_id bookmark)`, the id
     * of the collection being bookmarked. The content *type* is a fixed keyword at that call site, so
     * it is supplied inside the boundary and never appears on the interop signature -- which is why
     * the operation takes a collection id alone.
     *
     * The OSS implementation of `check-allowed-content` is a no-op returning `true`
     * (`src/metabase/collections/models/collection.clj:487-491`), so on OSS this always yields
     * [ContentCheck.Ok]; the enterprise implementation is the one that can refuse
     * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:23-36`). The rejection text
     * is carried through untouched, and the `when` is exhaustive so a future [ContentCheck] member
     * cannot be silently treated as acceptance.
     */
    private fun collectionContentGuard(target: TargetKind, itemId: Long): () -> Unit =
        if (target == TargetKind.COLLECTION) {
            {
                when (val check = facade.checkAllowedContent(itemId)) {
                    ContentCheck.Ok -> Unit
                    is ContentCheck.Rejected -> throw BookmarkContentRejectedException(check.message)
                }
            }
        } else {
            {}
        }

    /**
     * Maps a persisted row onto the response body.
     *
     * The item-id column name is taken from the row rather than re-derived from the [TargetKind]: the
     * repository already carries the physical name it wrote, and deriving it a second time would put
     * the same five-way mapping in two places for them to disagree over.
     */
    private fun rowDtoOf(row: BookmarkRow): BookmarkRowDto =
        BookmarkRowDto.forColumn(
            column = row.itemIdColumnName,
            itemId = row.itemId,
            id = row.id,
            userId = row.userId,
            createdAt = renderCreatedAt(row),
        )

    /**
     * Renders `created_at` the way the retained stack renders it, for the engine that produced it.
     *
     * The retained response is the raw row, and its timestamp is serialized by the JSON middleware:
     * `(json/add-encoder Temporal (fn [t g] (write-string g (u.date/format t))))`
     * (`src/metabase/server/middleware/json.clj:26`), where `format` chooses the formatter by the
     * value's own type -- `OffsetDateTime`, `ZonedDateTime` and `Instant` all render as
     * `:iso-offset-date-time`, and only a `LocalDateTime` renders as `:iso-local-date-time`
     * (`src/metabase/util/date_2.clj:59-67`). Which of those the retained code holds is decided by
     * `src/metabase/app_db/jdbc_protocols.clj:108-140`, and on **every** engine it is an
     * `OffsetDateTime`. So this rendering always carries a zone, and the only question is which
     * offset:
     *
     *  - [TimestampStorage.NAIVE] -- MySQL and MariaDB store a bare `timestamp(6)`, and the retained
     *    reader converts it with
     *    `(t/with-offset-same-instant (t/offset-date-time t (t/zone-id)) (t/zone-offset 0))`
     *    (`src/metabase/app_db/jdbc_protocols.clj:128-136`): the wall clock is interpreted in the
     *    JVM default zone -- the repository has already done that -- and the result is rendered at
     *    offset **0**. The offset is fixed by that conversion and is therefore stated here rather
     *    than taken from the row.
     *  - [TimestampStorage.ZONED] -- PostgreSQL and H2 store `timestamp with time zone` and the
     *    retained reader asks the driver for an `OffsetDateTime`
     *    (`src/metabase/app_db/jdbc_protocols.clj:122-126`, `:138-140`), whose offset is rendered
     *    verbatim. PgJDBC always reports UTC, so PostgreSQL is `Z`; H2 reports whatever offset was
     *    in force when the column's `LOCALTIMESTAMP` default fired, which on a host that is not at
     *    UTC is not `Z`. [BookmarkRow.createdAtOffset] carries what the driver actually reported,
     *    and UTC is the fallback for a row that was not read from a driver at all.
     *
     * At offset 0 the ISO formatter writes `Z`, which is the observed baseline form
     * (`2026-08-22T23:55:00.594648Z`), and it emits a variable-width fraction -- omitted entirely at
     * whole seconds -- matching the retained formatter rather than imposing a fixed six digits.
     * `Instant.toString` is deliberately not used for the same reason: it groups the fraction in
     * threes and would write `.500` where the retained encoder writes `.5`.
     *
     * The `when` is exhaustive, so a fourth storage classification would fail compilation here.
     *
     * This is a rendering decision and not an engine branch of the kind `db/Dialect` owns: both
     * values are what the repository hands over for this exact purpose. AAP §0.10.2 governs the
     * per-engine lexical form -- JSON type, fractional-second precision and zone representation are
     * compared against the captured baseline, which is what the differential suite asserts.
     */
    private fun renderCreatedAt(row: BookmarkRow): String {
        val offset = when (row.timestampStorage) {
            TimestampStorage.NAIVE -> ZoneOffset.UTC
            TimestampStorage.ZONED -> row.createdAtOffset ?: ZoneOffset.UTC
        }
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(row.createdAt.atOffset(offset))
    }

    /**
     * Whether [itemId] can be represented by a 32-bit item-id column.
     *
     * The comparison is performed in `Long` arithmetic, so nothing is narrowed in order to decide
     * whether narrowing is safe. See [deleteBookmark] for why the answer is load-bearing there.
     */
    private fun isRepresentableAsItemIdColumn(itemId: Long): Boolean =
        itemId >= Int.MIN_VALUE.toLong() && itemId <= Int.MAX_VALUE.toLong()
}
