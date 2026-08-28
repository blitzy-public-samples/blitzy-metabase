/*
 * backend/bookmarks/src/test/kotlin/metabase/bookmarks/BookmarkControllerTest.kt
 *
 * The executable home of 31 of the 36 assertions the AAP section 0.10 test-suite gate counts, plus the
 * failure contracts and servlet-adapter obligations that gate names on top of them. It is the fourth and
 * heaviest file of the four in this package (AAP section 0.4.1: 24 sources + 4 tests), and there is
 * deliberately no fifth: every fake, recorder, request builder and JSON helper below is a private
 * declaration inside this file rather than a shared fixture.
 *
 * ---------------------------------------------------------------------------------------------------
 * Rules position
 * ---------------------------------------------------------------------------------------------------
 * `review_rules` returns exactly one line -- "No user rules provided." -- which is the complete
 * document, confirming AAP sections 0.8 and 0.11.2. No user rule governs this file, nothing entered its
 * scope on a rule's behalf, and the absence is not licence to lower the bar: enterprise-standard best
 * practice applies, and this file carries the heaviest fidelity burden in the module's source set.
 *
 * ---------------------------------------------------------------------------------------------------
 * What this file is allowed to touch, and why that is checked on bytecode
 * ---------------------------------------------------------------------------------------------------
 * AAP section 0.2.4, "one seam, enforced on bytecode": the root build's `:verifySeamBytecode` reads the
 * constant pool of every class this module compiles -- test classes included -- and fails on any
 * `metabase.compat` name outside the eight SPI types, or on any retained-language type at all.
 * `:verifySeamStringLiterals` does the same for string literals, which is the one thing bytecode cannot
 * show. Seven of the eight are used here (`HostServices`, `HostRequest`, `HostResponse`,
 * `BoundaryFacade`, `TargetKind`, `AccessResult`, `ContentCheck`); nothing else from that package is
 * named, in an import, a signature, a local or a literal. Provenance is cited as `api_test.clj:18` and
 * `api/common.clj:310-312` throughout for the same reason.
 *
 * ---------------------------------------------------------------------------------------------------
 * Hermeticism, and what a stand-in may and may not decide
 * ---------------------------------------------------------------------------------------------------
 * AAP section 0.9.1.2: `:bookmarks:test` is the module's own output plus its Gradle-resolved
 * dependencies, parent-loaded, with no JDBC driver, no connection pool and none of the retained test
 * harness. Beyond the module's dependencies the only test-scoped artifacts are `kotlin-test-junit5` and
 * `spring-test`; the version catalog declares no driver, no pool and no mocking library, and
 * `FAIL_ON_PROJECT_REPOS` stops a module adding a repository to fetch one. So the collaborators here are
 * hand-written: a recording [BoundaryFacade], hand-written fakes over the three substitutable data-access
 * interfaces, and a stub `DataSource` that is asserted never to be asked for a connection.
 *
 * Two limits on those stand-ins are worth stating, because they are what keeps the ported assertions
 * meaningful rather than circular:
 *
 *  1. The recording facade holds no permission logic of any kind -- no administrator shortcut, no
 *     hierarchy walk, no collection lookup. It records the call and returns a scripted answer. AAP
 *     section 0.2.4, "delegate decisions, never replicate them": a Kotlin restatement of a permission
 *     rule is how a port acquires a permission bug, and a test that restates one is how the port
 *     acquires it undetected. Where a row needs a 403 the answer is scripted [AccessResult.Denied].
 *  2. [FakeApplicationDb] models the six bookmark tables and the five item tables as data, and emulates
 *     exactly two things the retained SQL does and the module does not: the archived predicate
 *     (`models/bookmark.clj:163-166`) and the `ORDER BY bookmark_ordering.ordering, created_at DESC`
 *     (`models/bookmark.clj:172-177`). Without those two, rows 16, 18, 20, 26, 27, 33 and 34 would have
 *     nothing to observe. The SQL's own fidelity is *not* claimed here -- it is the golden-dataset
 *     comparison in `backend/module-verification`, on all three engines -- and neither is database
 *     truth. What this file proves is wire-shape and dispatch fidelity.
 *
 * ---------------------------------------------------------------------------------------------------
 * Every assertion travels the production dispatch route
 * ---------------------------------------------------------------------------------------------------
 * AAP section 0.4.4 requires that each of the four routes resolves and that every error path travels
 * production dispatch rather than a test shortcut, "because a silently unregistered exception resolver is
 * the failure mode this design is most exposed to". So there is no standalone mock-dispatch setup, no direct
 * controller-method call and no hand-built exception resolver anywhere below. Every request is a real
 * [HostRequest] converted by the production `HostServletRequest`, dispatched through the real
 * `DispatcherServlet` of a real Spring Boot context, and read back through the production
 * `HostServletResponse` -- the same four steps `BookmarksModule.handle` performs, on the calling thread.
 *
 * The context is started through the sanctioned factory, `BookmarksApplication.start(host, loader,
 * configure)`, and the customizer hook does exactly two things: it activates the `test` profile (the
 * activation site the already-created `src/test/resources/application-test.properties` documents, since
 * Spring rejects a profile-activation key inside a profile-specific document), and it registers the three
 * persistence stand-ins. No key of that properties file is duplicated or contradicted here.
 *
 * Registration is by the *scanned* bean name. `ClassPathBeanDefinitionScanner` treats an explicitly
 * registered definition as compatible with its own candidate and skips it, so exactly one bean of each
 * type exists and injection is unambiguous; `isPrimary` is set as well so that a future rename of a
 * component cannot silently produce two candidates instead of one substitution.
 *
 * ---------------------------------------------------------------------------------------------------
 * The prefix-relative path model
 * ---------------------------------------------------------------------------------------------------
 * `handlers.clj:12-25`: `split-path` yields `[path "/"]` when there is no second slash, and
 * `-route-map-handler` performs `(assoc request :path-info rest-of-path)` *before* invoking the handler.
 * The module is therefore handed `"/"`, `"/ordering"` and `"/card/42"` -- never `/api/bookmark/...`.
 * Getting that wrong answers 404 on all four routes at once (AAP section 0.7.4), which is why route
 * resolution is asserted directly, by observing the collaborator each route must reach, rather than
 * inferred from a request that happened to return 200.
 *
 * ---------------------------------------------------------------------------------------------------
 * Error bodies come from captured baselines
 * ---------------------------------------------------------------------------------------------------
 * All 42 round trips in `test/metabase/bookmarks/api_test.clj` assert a success status, so the retained
 * suite constrains no error shape at all. The bodies asserted here are the captured ones: the three
 * frozen plain-text bodies the AAP states verbatim (`Bookmark already exists`, `Not found.`,
 * `You don't have permissions to do that.`), and the Malli-shaped validation body with its two top-level
 * keys, its `describe` leaves and its humanized `, received: ` clause. Nothing is invented, and no
 * assertion is weakened to accommodate a guess.
 *
 * One body has no assertion because it has no existence: there is none for an unmatched path or method
 * under the prefix. The module DECLINES such a request -- `BookmarksModule.handle` returns null, which
 * compat answers as `(respond nil)` -- so the framework is never asked and emits nothing, and the answer
 * the client eventually receives is the host's own terminal 404
 * (`src/metabase/api_routes/routes.clj:150-153`), localized by the host. What is asserted here is that
 * the request is declined and that nothing downstream was reached; the answer the host then composes for
 * it belongs to the differential suite, which is the only leg that can compare it.
 *
 * ---------------------------------------------------------------------------------------------------
 * Every dynamic case carries its own identity in the JUnit XML
 * ---------------------------------------------------------------------------------------------------
 * A `@TestFactory` case is reported as `(classname, name)` where `name` is the DISPLAY NAME of the
 * dynamic test and the factory method's own name appears nowhere. Three factories here iterate the same
 * five targets, so naming a case after the target alone gave five identities to fifteen executable
 * cases: a report consumer could not tell which factory a failure came from, and a per-test-identity
 * count of this class disagreed with the number of cases that ran. Every dynamic name below therefore
 * begins with a short phrase naming its FACTORY's purpose -- `duplicate create: card`,
 * `content validation: card`, `path variables: card` -- and the invariant is checkable rather than
 * stylistic: group every `TEST-<class>.xml` under each module's `build/test-results/test` directory by
 * `(classname, name)` and no key may repeat.
 *
 * ---------------------------------------------------------------------------------------------------
 * What lives elsewhere
 * ---------------------------------------------------------------------------------------------------
 *  - `api_test.clj:59`, `:76` and `:78` drive another module's endpoint and need the composed stack:
 *    `metabase.verification.BookmarkCrossEndpointTest` in `backend/module-verification`. No test below
 *    attempts them.
 *  - The golden-dataset SQL comparison and `bookmark_test.clj:7-9`: `BookmarksUnionQueryTest`, same
 *    module. Packaging, classloader and thread-context-classloader behaviour: `ModulePackagingTest`,
 *    same module -- a test written here would run against parent-loaded output and pass while proving
 *    nothing about the packaged artifact.
 *  - The 342-case facade allow/deny matrix, the entry-point ABI and the scope guard, and the loader
 *    delegation table: the three test classes of `backend/clojure-compat`.
 *  - The normalizer pipeline, the engine branches and the pure orchestration units: the three sibling
 *    files in this package.
 */

package metabase.bookmarks

import jakarta.servlet.ServletContext
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import metabase.bookmarks.db.BookmarkCreateOutcome
import metabase.bookmarks.db.BookmarkOrderingEntry
import metabase.bookmarks.db.BookmarkOrderingRepository
import metabase.bookmarks.db.BookmarkRepository
import metabase.bookmarks.db.BookmarkRow
import metabase.bookmarks.db.BookmarksUnionQuery
import metabase.bookmarks.db.TimestampStorage
import metabase.bookmarks.servlet.HostServletRequest
import metabase.bookmarks.servlet.HostServletResponse
import metabase.bookmarks.servlet.NoOpWebServerFactory
import metabase.bookmarks.service.BookmarkTargets
import metabase.bookmarks.web.dto.BookmarkOrderingDto
import metabase.bookmarks.web.dto.BookmarkRowDto
import metabase.bookmarks.web.dto.ReorderRequest
import metabase.compat.AccessResult
import metabase.compat.BoundaryFacade
import metabase.compat.ContentCheck
import metabase.compat.HostRequest
import metabase.compat.HostResponse
import metabase.compat.HostServices
import metabase.compat.ModuleHandler
import metabase.compat.TargetKind
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.web.servlet.DispatcherServlet
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.PrintWriter
import java.lang.reflect.AnnotatedParameterizedType
import java.sql.Connection
import java.time.Instant
import java.util.Locale
import java.util.function.Supplier
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

// =========================================================================================
// Fixed values shared by the stand-ins and the assertions
// =========================================================================================

/**
 * The principal every request in this class acts as.
 *
 * A single value, because none of the 31 rows turns on *which* user is acting -- the retained suite runs
 * them all as `:rasta` -- and because the identity operation's own fidelity is asserted against real
 * bindings in `backend/clojure-compat`. What matters here is that the id the facade returned is the id the
 * data access is asked about, which one value proves as well as five.
 */
private const val ACTING_USER_ID: Int = 41

/** Journal name for `BoundaryFacade.currentUserId`. */
private const val EVENT_CURRENT_USER_ID: String = "facade.currentUserId"

/** Journal name for `BoundaryFacade.checkRead`, with its target and id. */
private const val EVENT_CHECK_READ: String = "facade.checkRead"

/** Journal name for `BoundaryFacade.checkWrite`. Expected never to appear (AAP section 0.9.3 C-7). */
private const val EVENT_CHECK_WRITE: String = "facade.checkWrite"

/** Journal name for `BoundaryFacade.checkAllowedContent`, with the collection id. */
private const val EVENT_CHECK_ALLOWED_CONTENT: String = "facade.checkAllowedContent"

/** Journal name for the pre-insert existence check of `api.clj:55-57`. */
private const val EVENT_DUPLICATE_PROBE: String = "repository.duplicateProbe"

/** Journal name for the insert of `api.clj:58`. */
private const val EVENT_INSERT: String = "repository.insert"

/** Journal name for the read-back that makes the response the raw persisted row. */
private const val EVENT_READ_BACK: String = "repository.readBack"

/** Journal name for the delete of `api.clj:64-74`. */
private const val EVENT_DELETE: String = "repository.delete"

/** Journal name for the ordering replacement of `models/bookmark.clj:180-187`. */
private const val EVENT_REPLACE_ORDERING: String = "orderingRepository.replaceOrdering"

/** Journal name for the list query of `api.clj:37-42`. */
private const val EVENT_LIST_QUERY: String = "unionQuery.bookmarksForUser"

/**
 * The physical item-id column one target's bookmark table carries.
 *
 * Read from `BookmarkRowDto`'s own constants rather than restated, so a rename of a wire column cannot
 * leave this file asserting the old name while the module emits the new one.
 */
private fun itemIdColumnOf(target: TargetKind): String = when (target) {
    TargetKind.CARD -> BookmarkRowDto.CARD_ID_COLUMN
    TargetKind.DASHBOARD -> BookmarkRowDto.DASHBOARD_ID_COLUMN
    TargetKind.COLLECTION -> BookmarkRowDto.COLLECTION_ID_COLUMN
    TargetKind.DOCUMENT -> BookmarkRowDto.DOCUMENT_ID_COLUMN
    TargetKind.EXPLORATION -> BookmarkRowDto.EXPLORATION_ID_COLUMN
}

// =========================================================================================
// The six bookmark tables and the five item tables, as data
// =========================================================================================

/**
 * One row of an item table -- `report_card`, `report_dashboard`, `collection`, `document` or
 * `exploration` -- reduced to the columns the list query projects.
 *
 * Modelled separately from the bookmark row on purpose. Row 14 (`api_test.clj:86`) changes the card's
 * `type` *after* the bookmark exists and expects the list to report the new value, which is a property of
 * the join rather than of the bookmark; folding the item's columns into the bookmark row would have made
 * that assertion untestable and quietly wrong.
 */
private data class ItemRecord(
    val name: String,
    val archived: Boolean = false,
    val cardType: String? = null,
    val display: String? = null,
    val description: String? = null,
    val authorityLevel: String? = null,
    val remoteSynced: Boolean? = null,
)

/** The identity of an item row: which table, and which primary key in it. */
private data class ItemKey(val target: TargetKind, val itemId: Long)

/**
 * One row of a bookmark table -- `card_bookmark`, `dashboard_bookmark`, `collection_bookmark`,
 * `document_bookmark` or `exploration_bookmark`.
 *
 * [createdAt] is assigned deterministically by [FakeApplicationDb], never from a clock, so the secondary
 * sort is reproducible and no test depends on execution time.
 */
private data class BookmarkRecord(
    val id: Long,
    val userId: Long,
    val target: TargetKind,
    val itemId: Long,
    val createdAt: Instant,
)

/**
 * The in-memory stand-in for the six bookmark tables, the five item tables they join to, and
 * `bookmark_ordering`.
 *
 * It emulates two clauses of the retained list query and nothing else:
 *
 *  - the archived predicate, five `(archived = false OR archived IS NULL)` conjuncts
 *    (`models/bookmark.clj:163-166`), as a filter on the joined item row;
 *  - `ORDER BY bookmark_ordering.ordering, created_at DESC` (`models/bookmark.clj:172-177`), with rows
 *    that have no ordering row sorted after those that do.
 *
 * Everything else is storage. In particular it makes no authorization decision, applies no duplicate
 * rule of its own beyond the unique constraint the tables actually carry, and never inspects a request.
 */
private class FakeApplicationDb {

    private val items = LinkedHashMap<ItemKey, ItemRecord>()
    private val bookmarks = mutableListOf<BookmarkRecord>()
    private val orderings = LinkedHashMap<Long, List<BookmarkOrderingEntry>>()
    private var nextBookmarkId = FIRST_BOOKMARK_ID
    private var insertSequence = 0L

    /** Every bookmark row currently stored, in insertion order. */
    val bookmarkRows: List<BookmarkRecord> get() = bookmarks.toList()

    /** Clears every table. Called from the per-test reset so no test inherits another's state. */
    fun clear() {
        items.clear()
        bookmarks.clear()
        orderings.clear()
        nextBookmarkId = FIRST_BOOKMARK_ID
        insertSequence = 0L
    }

    /** Inserts (or replaces) an item row -- the equivalent of `mt/with-temp` on an item model. */
    fun putItem(target: TargetKind, itemId: Long, item: ItemRecord) {
        items[ItemKey(target, itemId)] = item
    }

    /**
     * Mutates an existing item row, which is what `t2/update! :model/Card card-id {:type :model}` at
     * `api_test.clj:85` does between rows 13 and 14.
     */
    fun updateItem(target: TargetKind, itemId: Long, change: (ItemRecord) -> ItemRecord) {
        val key = ItemKey(target, itemId)
        val current = requireNotNull(items[key]) {
            "No ${target.name} item with id $itemId has been seeded, so it cannot be updated."
        }
        items[key] = change(current)
    }

    /**
     * Inserts a bookmark row directly, bypassing the API.
     *
     * This is the faithful equivalent of the `bookmark-models` helper at `api_test.clj:88-117`, which
     * issues `t2/insert!` against the bookmark models rather than driving `POST`. It backs rows 15, 16,
     * 18, 20, 26, 27, 33 and 34: driving `POST` first would change what those rows measure, because the
     * create path adds a permission decision and a duplicate probe the retained helper never performs.
     */
    fun seedBookmark(userId: Long, target: TargetKind, itemId: Long): BookmarkRecord {
        require(items.containsKey(ItemKey(target, itemId))) {
            "Seed the ${target.name} item with id $itemId before bookmarking it: the list query joins " +
                "the bookmark row to its item, and a bookmark whose item is absent cannot occur behind " +
                "the foreign key the real schema declares."
        }
        val row = BookmarkRecord(
            id = nextBookmarkId++,
            userId = userId,
            target = target,
            itemId = itemId,
            createdAt = BASE_CREATED_AT.plusSeconds(insertSequence++),
        )
        bookmarks += row
        return row
    }

    /** `true` when the unique `(user_id, <item>_id)` constraint would reject another insert. */
    fun containsBookmark(userId: Long, target: TargetKind, itemId: Long): Boolean =
        bookmarks.any { row -> row.userId == userId && row.target == target && row.itemId == itemId }

    /** Deletes by `(user_id, <item>_id)`, exactly as the retained `t2/delete!` does, and reports the count. */
    fun deleteBookmark(userId: Long, target: TargetKind, itemId: Long): Int {
        val doomed = bookmarks.filter { row ->
            row.userId == userId && row.target == target && row.itemId == itemId
        }
        bookmarks.removeAll(doomed)
        return doomed.size
    }

    /** Replaces every `bookmark_ordering` row for one user, which is what `save-ordering!` does. */
    fun replaceOrdering(userId: Long, entries: List<BookmarkOrderingEntry>) {
        if (entries.isEmpty()) {
            orderings.remove(userId)
        } else {
            orderings[userId] = entries.toList()
        }
    }

    /** The `bookmark_ordering` rows currently stored for one user, in `ordering` order. */
    fun orderingOf(userId: Long): List<BookmarkOrderingEntry> = orderings[userId].orEmpty()

    /**
     * The rows the list query would return for one user: joined, archived-filtered and ordered, each
     * projected into the 21 aliases `BookmarksUnionQuery.RESULT_ALIASES` names.
     */
    fun listRowsFor(userId: Long): List<Map<String, Any?>> {
        val ordering = orderingOf(userId)
        return bookmarks
            .asSequence()
            .filter { row -> row.userId == userId }
            .mapNotNull { row -> items[ItemKey(row.target, row.itemId)]?.let { item -> row to item } }
            .filterNot { (_, item) -> item.archived }
            .sortedWith(listOrder(ordering))
            .map { (row, item) -> project(row, item) }
            .toList()
    }

    /**
     * `ORDER BY bookmark_ordering.ordering, created_at DESC`, with unordered rows last.
     *
     * The NULL position differs by engine -- `:asc-nulls-last` on PostgreSQL and H2, plain `:asc` on
     * MySQL, where NULLs sort first (`models/bookmark.clj:172-177`, and the AAP's correction of the
     * source comment). This stand-in takes the PostgreSQL and H2 position, because that is the arrangement
     * the retained assertions were written against; the per-engine difference is asserted where it can be
     * observed, against real engines, in `backend/module-verification`.
     */
    private fun listOrder(ordering: List<BookmarkOrderingEntry>): Comparator<Pair<BookmarkRecord, ItemRecord>> {
        val rank = ordering.withIndex().associate { (position, entry) ->
            (entry.type to entry.itemId) to position
        }
        return Comparator { left, right ->
            val leftRank = rank[BookmarkTargets.wireNameOf(left.first.target) to left.first.itemId]
            val rightRank = rank[BookmarkTargets.wireNameOf(right.first.target) to right.first.itemId]
            when {
                leftRank != null && rightRank != null -> leftRank.compareTo(rightRank)
                leftRank != null -> -1
                rightRank != null -> 1
                else -> right.first.createdAt.compareTo(left.first.createdAt)
            }
        }
    }

    /**
     * Projects one joined row into the alias set the retained `SELECT` emits.
     *
     * Every one of the 21 aliases is present, `null` where the branch does not own the column, because
     * that -- not a shorter map -- is what `bookmarks-for-user` hands the normalizer, and the
     * nil-dropping the wire contract depends on is a property of what the normalizer receives.
     *
     * The three unqualified aliases hold `created_at`, `type` and `item_id`; the qualified ones are the
     * `mdb/qualify` form `<table_name>.<field>`. `collection.name` and `collection.description` are
     * emitted only for a collection bookmark, and `collection.authority_level` and
     * `collection.is_remote_synced` for the three branches whose `collection_id` the join can match --
     * document and exploration NULL-pad it, so their collection projections are always null.
     */
    private fun project(row: BookmarkRecord, item: ItemRecord): Map<String, Any?> {
        val projected = LinkedHashMap<String, Any?>(BookmarksUnionQuery.RESULT_ALIASES.size)
        BookmarksUnionQuery.RESULT_ALIASES.forEach { alias -> projected[alias] = null }
        projected[BookmarksUnionQuery.ALIAS_CREATED_AT] = row.createdAt
        projected[BookmarksUnionQuery.ALIAS_TYPE] = BookmarkTargets.wireNameOf(row.target)
        projected[BookmarksUnionQuery.ALIAS_ITEM_ID] = row.itemId
        when (row.target) {
            TargetKind.CARD -> {
                projected[BookmarksUnionQuery.ALIAS_CARD_NAME] = item.name
                projected[BookmarksUnionQuery.ALIAS_CARD_CARD_TYPE] = item.cardType
                projected[BookmarksUnionQuery.ALIAS_CARD_DISPLAY] = item.display
                projected[BookmarksUnionQuery.ALIAS_CARD_DESCRIPTION] = item.description
                projected[BookmarksUnionQuery.ALIAS_CARD_ARCHIVED] = item.archived
                projectCollectionJoin(projected, item)
            }
            TargetKind.DASHBOARD -> {
                projected[BookmarksUnionQuery.ALIAS_DASHBOARD_NAME] = item.name
                projected[BookmarksUnionQuery.ALIAS_DASHBOARD_DESCRIPTION] = item.description
                projected[BookmarksUnionQuery.ALIAS_DASHBOARD_ARCHIVED] = item.archived
                projectCollectionJoin(projected, item)
            }
            TargetKind.COLLECTION -> {
                projected[BookmarksUnionQuery.ALIAS_COLLECTION_NAME] = item.name
                projected[BookmarksUnionQuery.ALIAS_COLLECTION_DESCRIPTION] = item.description
                projected[BookmarksUnionQuery.ALIAS_COLLECTION_ARCHIVED] = item.archived
                projectCollectionJoin(projected, item)
            }
            TargetKind.DOCUMENT -> {
                projected[BookmarksUnionQuery.ALIAS_DOCUMENT_NAME] = item.name
                projected[BookmarksUnionQuery.ALIAS_DOCUMENT_ARCHIVED] = item.archived
            }
            TargetKind.EXPLORATION -> {
                projected[BookmarksUnionQuery.ALIAS_EXPLORATION_NAME] = item.name
                projected[BookmarksUnionQuery.ALIAS_EXPLORATION_DESCRIPTION] = item.description
                projected[BookmarksUnionQuery.ALIAS_EXPLORATION_ARCHIVED] = item.archived
            }
        }
        return projected
    }

    /** The two collection columns the join contributes to a card, dashboard or collection row. */
    private fun projectCollectionJoin(projected: MutableMap<String, Any?>, item: ItemRecord) {
        projected[BookmarksUnionQuery.ALIAS_COLLECTION_AUTHORITY_LEVEL] = item.authorityLevel
        projected[BookmarksUnionQuery.ALIAS_COLLECTION_IS_REMOTE_SYNCED] = item.remoteSynced
    }

    private companion object {
        /** The first surrogate key handed out, so an asserted `id` is a plausible positive integer. */
        const val FIRST_BOOKMARK_ID: Long = 101L

        /**
         * The instant every seeded bookmark's `created_at` is derived from, one second per insert.
         *
         * Fixed rather than read from a clock: `created_at DESC` is the list query's secondary sort, so a
         * wall-clock value would make row order depend on how fast the test ran.
         */
        val BASE_CREATED_AT: Instant = Instant.parse("2026-05-01T12:00:00Z")
    }
}

// =========================================================================================
// The recorders and the stand-ins
// =========================================================================================

/**
 * An ordered log of every collaborator call one request made.
 *
 * Route resolution is asserted by observing which collaborator a path reached (AAP section 0.4.4), and
 * several failure contracts are assertions that a collaborator was *not* reached -- the duplicate probe
 * after a 404, `checkAllowedContent` for a non-collection target, anything at all for a request the
 * module declines. Both directions need the same instrument, and an ordered log gives the ordering
 * assertions
 * (404 before 403, the content check after the duplicate probe) for free.
 */
private class CallJournal {

    private val entries = mutableListOf<String>()

    fun record(event: String) {
        entries += event
    }

    fun clear() = entries.clear()

    /** Every event, in call order, with its arguments. */
    fun events(): List<String> = entries.toList()

    /** Every event's name with its argument list stripped, in call order. */
    fun names(): List<String> = entries.map { event -> event.substringBefore('(') }

    /** How many times one named operation was called. */
    fun countOf(name: String): Int = names().count { it == name }
}

/**
 * A [BoundaryFacade] that records and answers, and decides nothing.
 *
 * AAP section 0.2.4, "delegate decisions, never replicate them", read as a constraint on the test as much
 * as on the module: there is no permission logic here. No administrator shortcut, no collection-hierarchy
 * walk, no notion of a group or a grant. Each operation appends to the journal and returns the value the
 * test scripted. Row 10 (`api_test.clj:68`), whose retained form grants collection-read permission to the
 * all-users group under `mt/with-non-admin-groups-no-root-collection-perms`, is expressed here as the
 * scripted answer that grant produces -- [AccessResult.Allowed] -- because the grant's *effect* is what
 * the endpoint observes and the grant's *evaluation* is the 342-case matrix in `backend/clojure-compat`.
 */
private class RecordingFacade(private val journal: CallJournal) : BoundaryFacade {

    /** The principal every request resolves to. `null` models a caller with no bound identity. */
    var scriptedUserId: Int? = ACTING_USER_ID

    /** The answer [checkRead] returns, whatever it is asked. */
    var scriptedRead: AccessResult = AccessResult.Allowed

    /** The answer [checkWrite] returns. No endpoint calls it; see AAP section 0.9.3 C-7. */
    var scriptedWrite: AccessResult = AccessResult.Allowed

    /** The answer [checkAllowedContent] returns. */
    var scriptedContent: ContentCheck = ContentCheck.Ok

    /** Every `(target, id)` pair [checkRead] was asked about, in order. */
    val readArguments = mutableListOf<Pair<TargetKind, Long>>()

    /** Every collection id [checkAllowedContent] was asked about, in order. */
    val contentArguments = mutableListOf<Long>()

    fun reset() {
        scriptedUserId = ACTING_USER_ID
        scriptedRead = AccessResult.Allowed
        scriptedWrite = AccessResult.Allowed
        scriptedContent = ContentCheck.Ok
        readArguments.clear()
        contentArguments.clear()
    }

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

/**
 * The stand-in for `BookmarkRepository`, over [FakeApplicationDb].
 *
 * It reproduces the three statements the retained create path issues in the order it issues them
 * (`api.clj:55-58`): the duplicate probe, then -- and only when the probe found nothing -- the
 * `preInsert` hook the service supplies for the collection content validation, then the insert and the
 * read-back. Each is journalled separately so the ordering is observable, which is what makes "the
 * content check runs after the duplicate probe" and "a 404 issues no statement" assertable.
 *
 * `created_at` and the surrogate `id` come from the stored row, never from a clock or a counter local to
 * this class, so the timestamp a `POST` response carries is a fixed literal derived from
 * [FakeApplicationDb]'s deterministic base instant.
 */
private class FakeBookmarkRepository(
    private val journal: CallJournal,
    private val db: FakeApplicationDb,
) : BookmarkRepository {

    /** The storage the read-back reports, which decides how `created_at` is rendered on the wire. */
    var timestampStorage: TimestampStorage = TimestampStorage.ZONED

    override fun create(
        target: TargetKind,
        itemId: Long,
        userId: Long,
        preInsert: () -> Unit,
    ): BookmarkCreateOutcome {
        journal.record("$EVENT_DUPLICATE_PROBE(${target.name},$itemId,$userId)")
        if (db.containsBookmark(userId, target, itemId)) {
            return BookmarkCreateOutcome.AlreadyExists
        }
        preInsert()
        val stored = db.seedBookmark(userId, target, itemId)
        journal.record("$EVENT_INSERT(${target.name},$itemId,$userId)")
        journal.record("$EVENT_READ_BACK(${stored.id})")
        return BookmarkCreateOutcome.Created(
            BookmarkRow(
                id = stored.id,
                userId = stored.userId,
                itemId = stored.itemId,
                itemIdColumnName = itemIdColumnOf(target),
                createdAt = stored.createdAt,
                timestampStorage = timestampStorage,
            ),
        )
    }

    override fun delete(target: TargetKind, itemId: Long, userId: Long): Int {
        journal.record("$EVENT_DELETE(${target.name},$itemId,$userId)")
        return db.deleteBookmark(userId, target, itemId)
    }
}

/**
 * The stand-in for `BookmarkOrderingRepository`.
 *
 * One method, one recorded call carrying the entries verbatim, and the replacement applied to
 * [FakeApplicationDb]. The retained implementation's two separately committed transactions
 * (`models/bookmark.clj:180-187`, AAP section 0.7.2) are a property of the SQL rather than of this
 * interface, so nothing here emulates them: the transaction-boundary fidelity they express is asserted
 * against a real engine in `backend/module-verification`, and what is asserted here is that the request's
 * orderings arrive at this interface complete, in order and unaltered.
 */
private class FakeOrderingRepository(
    private val journal: CallJournal,
    private val db: FakeApplicationDb,
) : BookmarkOrderingRepository {

    /** Every replacement this repository was asked to perform, in order. */
    val calls = mutableListOf<Pair<Long, List<BookmarkOrderingEntry>>>()

    fun reset() = calls.clear()

    override fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int {
        val entries = orderings.toList()
        calls += userId to entries
        journal.record("$EVENT_REPLACE_ORDERING($userId,${entries.size})")
        db.replaceOrdering(userId, entries)
        return entries.size
    }
}

/**
 * The stand-in for `BookmarksUnionQuery`.
 *
 * It answers from [FakeApplicationDb], which is what makes the archived and ordering rows observable, and
 * records the principal it was asked about -- the assertion behind "the resolved principal is what the
 * union query is asked about" and behind the absence of any per-item permission check on `GET`
 * (`api.clj:37-42`, AAP section 0.9.3 C-7).
 */
private class FakeUnionQuery(
    private val journal: CallJournal,
    private val db: FakeApplicationDb,
) : BookmarksUnionQuery {

    /** Every user id this query was asked about, in order. */
    val userIds = mutableListOf<Int>()

    fun reset() = userIds.clear()

    override fun bookmarksForUser(userId: Int): List<Map<String, Any?>> {
        journal.record("$EVENT_LIST_QUERY($userId)")
        userIds += userId
        return db.listRowsFor(userId.toLong())
    }
}

/**
 * The host `DataSource` handed in through [HostServices], which must never be asked for a connection.
 *
 * `HostServices` takes a non-null `DataSource`, and `ModuleHandler.init` is contractually forbidden from
 * opening one: it is reached from an unconditional top-level definition on the retained side, evaluated
 * during the release ahead-of-time compilation sweep, so a connection attempt there would fire at build
 * time against no database at all. This stub therefore counts every attempt and refuses it, and the count
 * is asserted to be zero after start-up and after every request this class issues.
 *
 * Every other member is a plain, honest implementation of the JDK interface. Nothing here needs a driver,
 * a pool or a URL, which is what lets the module's persistence configuration be the real one.
 */
private class RefusingDataSource : DataSource {

    /** How many times a connection was asked for. Expected to stay at zero. */
    var connectionAttempts: Int = 0
        private set

    private var loginTimeoutSeconds: Int = 0
    private var writer: PrintWriter? = null

    override fun getConnection(): Connection = refuse()

    override fun getConnection(username: String?, password: String?): Connection = refuse()

    /**
     * Counts the attempt and refuses it.
     *
     * Both arities call this rather than one delegating to the other, so the class contains no acquisition
     * call site at all: the only two mentions of the operation are the two overrides the JDK interface
     * obliges this class to declare.
     */
    private fun refuse(): Nothing {
        connectionAttempts++
        throw UnsupportedOperationException(
            "The bookmarks module asked the host application database for a connection during a " +
                "hermetic unit test. :bookmarks:test carries no JDBC driver and no pool by design " +
                "(AAP section 0.9.1.2), and neither ModuleHandler.init nor any assertion in this class " +
                "may open one. An assertion that genuinely needs a database belongs in " +
                "backend/module-verification.",
        )
    }

    override fun getLogWriter(): PrintWriter? = writer

    override fun setLogWriter(out: PrintWriter?) {
        writer = out
    }

    override fun setLoginTimeout(seconds: Int) {
        loginTimeoutSeconds = seconds
    }

    override fun getLoginTimeout(): Int = loginTimeoutSeconds

    override fun getParentLogger(): Logger = Logger.getLogger(RefusingDataSource::class.java.name)

    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw UnsupportedOperationException(
        "RefusingDataSource wraps nothing, so it cannot be unwrapped as ${iface?.name}.",
    )

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

// =========================================================================================
// The test class
// =========================================================================================

/**
 * The ported `/api/bookmark` REST surface, asserted through production dispatch.
 *
 * See the file header for the seam, hermeticism and dispatch constraints this class works under, and for
 * what deliberately lives elsewhere. Each of the 31 ported rows is one `@Test` whose `@DisplayName` names
 * the retained `deftest` and the assertion line it carries, so `backend/bookmarks/PARITY.md` can be
 * reconciled against this file row by row.
 *
 * The Spring context is started once for the class -- it is expensive and nothing in it is mutated by a
 * request -- while the journal, the recording facade, the three stand-ins and the whole in-memory database
 * are reset before every test, so no test depends on another's state or on execution order.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BookmarkControllerTest {

    private val journal = CallJournal()
    private val db = FakeApplicationDb()
    private val facade = RecordingFacade(journal)
    private val repository = FakeBookmarkRepository(journal, db)
    private val orderingRepository = FakeOrderingRepository(journal, db)
    private val unionQuery = FakeUnionQuery(journal, db)
    private val hostDataSource = RefusingDataSource()

    /**
     * A mapper built here rather than taken from the context.
     *
     * Reading a response with the very mapper that wrote it would make the serialization contract assert
     * itself. This one is a bare Jackson mapper with no module and no inclusion setting, so a key the
     * module's `NON_NULL` configuration dropped is genuinely absent from what these assertions see, and a
     * value's JSON type is whatever the wire actually carried.
     */
    private val json: JsonMapper = JsonMapper.builder().build()

    private lateinit var moduleContext: ConfigurableApplicationContext
    private lateinit var dispatcherServlet: DispatcherServlet
    private lateinit var moduleServletContext: ServletContext

    // -------------------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------------------

    /**
     * Starts the real Boot context through the sanctioned factory, once for the class.
     *
     * The customizer hook does exactly two things, and neither of them touches
     * `src/test/resources/application-test.properties`, which is already complete:
     *
     *  1. activates the `test` profile, which is that document's only activation site, because Spring
     *     rejects a profile-activation key inside a profile-specific resource;
     *  2. registers the three persistence stand-ins as bean definitions under the names the component
     *     scan would give the Exposed implementations, so the scan treats its own candidates as already
     *     satisfied and skips them. Exactly one bean of each type therefore exists.
     *
     * Everything else in the context is production code: the controller, the controller advice, the
     * service, the normalizer, the web and Jackson configuration, the host configuration, the persistence
     * configuration, the no-op web-server factory and the stub servlet context. The only other
     * substitutions are the recording facade and the refusing `DataSource`, both handed in as the two
     * members of [HostServices].
     */
    @BeforeAll
    fun startModuleContext() {
        moduleContext = BookmarksApplication.start(
            HostServices(facade, hostDataSource),
            BookmarksApplication.defaultModuleLoader(),
        ) { application ->
            application.setAdditionalProfiles(TEST_PROFILE)
            application.addInitializers(
                ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    registerStandIns(context)
                },
            )
        }
        dispatcherServlet = moduleContext.getBean(DispatcherServlet::class.java)
        moduleServletContext = requireNotNull(dispatcherServlet.servletConfig) {
            "The module's DispatcherServlet has no ServletConfig, so Servlet.init was never called on " +
                "it and it would answer with no handler mappings, no message converters and no " +
                "exception resolvers."
        }.servletContext
    }

    @AfterAll
    fun stopModuleContext() {
        if (this::moduleContext.isInitialized) {
            moduleContext.close()
        }
    }

    @BeforeEach
    fun resetCollaborators() {
        journal.clear()
        db.clear()
        facade.reset()
        orderingRepository.reset()
        unionQuery.reset()
        repository.timestampStorage = TimestampStorage.ZONED
    }

    /**
     * Substitutes the three data-access collaborators, by the bean name the component scan would use.
     *
     * `isPrimary` is set as well. With matching names it is redundant, because the scanner skips its
     * candidate and only one definition exists; if a component is ever renamed it is what keeps injection
     * unambiguous instead of failing on two candidates, which is a failure that would present as an
     * unrelated context-start error.
     */
    private fun registerStandIns(context: ConfigurableApplicationContext) {
        val registry = context as GenericApplicationContext
        registry.registerBean(
            BOOKMARK_REPOSITORY_BEAN_NAME,
            BookmarkRepository::class.java,
            Supplier { repository },
            BeanDefinitionCustomizer { definition -> definition.isPrimary = true },
        )
        registry.registerBean(
            ORDERING_REPOSITORY_BEAN_NAME,
            BookmarkOrderingRepository::class.java,
            Supplier { orderingRepository },
            BeanDefinitionCustomizer { definition -> definition.isPrimary = true },
        )
        registry.registerBean(
            UNION_QUERY_BEAN_NAME,
            BookmarksUnionQuery::class.java,
            Supplier { unionQuery },
            BeanDefinitionCustomizer { definition -> definition.isPrimary = true },
        )
    }

    // -------------------------------------------------------------------------------------
    // Dispatch
    // -------------------------------------------------------------------------------------

    /**
     * Issues one request the way the module does in production.
     *
     * Four steps, the four `BookmarksModule.handle` performs for a request it owns, on the calling
     * thread: build the [HostRequest] with a prefix-relative `pathInfo`, adapt it with the production
     * `HostServletRequest`, call `service` on the real `DispatcherServlet`, and convert the captured
     * response with the production `HostServletResponse`. No shortcut exists past any of the four.
     *
     * It deliberately omits the ownership check `handle` applies FIRST, which is why every request issued
     * through it is one of the four published operations. That check is a decision about whether to
     * dispatch at all, so it is asserted against `BookmarksModule.handle` itself
     * ([aRequestOutsideThePublishedOperationsIsDeclined]) rather than reproduced here, where it would
     * only be able to confirm the framework's fallback.
     *
     * @param method one of `GET`, `POST`, `PUT` or `DELETE`; every caller below issues a published
     *   operation, since anything else is declined before the dispatcher in production.
     * @param pathInfo already relative to `/api/bookmark`, as `handlers.clj:18-25` rewrites it.
     * @param jsonBody the request entity; when non-null a JSON content type is sent with it by
     *   default, because that is what the retained middleware's re-serialization delivers.
     * @param queryString the raw query string, or null.
     * @param accept the `Accept` request header, or null to send none. The retained stack never reads
     *   it (`src/metabase/server/middleware/json.clj:56-68`), so every value must produce the same
     *   answer; `config/WebConfig.configureContentNegotiation` is what makes that true here, and the
     *   cases that pass a value are what measure it. Note that a value is sent as a real HTTP header
     *   rather than through any framework shortcut, since that is the only channel the module has.
     * @param contentType the `Content-Type` request header. Defaults to JSON when there is a body and
     *   to none when there is not — which is the production shape — and is set explicitly by the
     *   cases that exercise the retained `^application/(.+?\+)?json` parse rule
     *   (`src/metabase/server/middleware/json.clj:93-103`), including passing `null` WITH a body to
     *   reproduce a request that carried no content type at all.
     */
    private fun dispatch(
        method: String,
        pathInfo: String,
        jsonBody: String? = null,
        queryString: String? = null,
        accept: String? = null,
        contentType: String? = if (jsonBody == null) null else REQUEST_JSON_CONTENT_TYPE,
    ): HostResponse {
        val headers: Map<String, List<String>> = buildMap {
            contentType?.let { value -> put(REQUEST_CONTENT_TYPE_HEADER, listOf(value)) }
            accept?.let { value -> put(REQUEST_ACCEPT_HEADER, listOf(value)) }
        }
        val request = HostRequest(
            method,
            pathInfo,
            queryString,
            headers,
            ByteArrayInputStream(jsonBody?.encodeToByteArray() ?: ByteArray(0)),
        )
        val servletRequest = HostServletRequest(request, moduleServletContext)
        val servletResponse = HostServletResponse()
        dispatcherServlet.service(servletRequest, servletResponse)
        return servletResponse.toHostResponse()
    }

    /** `GET /api/bookmark`, in its prefix-relative form. */
    private fun getBookmarks(): HostResponse = dispatch(METHOD_GET, LIST_PATH)

    /** `POST /api/bookmark/{model}/{id}` for one target. */
    private fun postBookmark(target: TargetKind, itemId: Long): HostResponse =
        dispatch(METHOD_POST, itemPathOf(target, itemId))

    /** `DELETE /api/bookmark/{model}/{id}` for one target. */
    private fun deleteBookmark(target: TargetKind, itemId: Long): HostResponse =
        dispatch(METHOD_DELETE, itemPathOf(target, itemId))

    /** `PUT /api/bookmark/ordering` with the supplied `(type, item_id)` pairs, in order. */
    private fun putOrdering(vararg entries: Pair<String, Long>): HostResponse =
        dispatch(METHOD_PUT, ORDERING_PATH, orderingsBody(*entries))

    /** The prefix-relative item path for a target, built from the wire vocabulary the module publishes. */
    private fun itemPathOf(target: TargetKind, itemId: Long): String =
        "/" + BookmarkTargets.wireNameOf(target) + "/" + itemId

    /** A `PUT /ordering` body carrying the supplied pairs in the supplied order. */
    private fun orderingsBody(vararg entries: Pair<String, Long>): String =
        entries.joinToString(separator = ",", prefix = "{\"orderings\":[", postfix = "]}") { entry ->
            "{\"type\":\"" + entry.first + "\",\"item_id\":" + entry.second + "}"
        }

    /**
     * A single-element `PUT /ordering` body whose `item_id` is the supplied JSON text VERBATIM.
     *
     * [orderingsBody] takes a `Long` and can therefore only ever produce one lexical form. The
     * `item_id` decode rows need the others -- `1e3`, `1.00000000000000001`, `"abc"`, `1e400` -- and
     * a lexical contract cannot be asserted through a builder that normalizes the literal away, so
     * the text is interpolated exactly as given, including its quotes when it is a JSON string.
     *
     * @param rawItemId the `item_id` value as JSON source text.
     */
    /**
     * A `PUT /ordering` body whose `orderings` member is [orderings] verbatim and which additionally
     * carries an UNDECLARED member nested [depth] arrays deep.
     *
     * The nesting hangs off a member the schema ignores, so the depth is the only thing under test:
     * `orderings` is whatever the case wants it to be, and a refusal can only have come from the
     * parser. Built with a `StringBuilder` rather than `repeat` so a thousand-level body costs one
     * allocation, since these cases run at depths up to 1000.
     *
     * @param depth how many arrays to nest the ignored member inside.
     * @param orderings the `orderings` value as JSON source text.
     */
    private fun deeplyNestedOrderingBody(depth: Int, orderings: String): String {
        val builder = StringBuilder(2 * depth + orderings.length + 32)
        builder.append("{\"orderings\":").append(orderings).append(",\"junk\":")
        repeat(depth) { builder.append('[') }
        builder.append('1')
        repeat(depth) { builder.append(']') }
        return builder.append('}').toString()
    }

    private fun orderingBodyWithRawItemId(rawItemId: String): String =
        "{\"orderings\":[{\"type\":\"" + BookmarkTargets.wireNameOf(TargetKind.CARD) +
            "\",\"item_id\":" + rawItemId + "}]}"

    // -------------------------------------------------------------------------------------
    // Seeding -- the equivalent of `mt/with-temp` plus `bookmark-models`
    // -------------------------------------------------------------------------------------

    /**
     * Seeds a card, defaulting to the fixture at `api_test.clj:15` -- named, `area`-displayed, a question.
     *
     * `description` takes no parameter because no retained fixture sets one on a card: every card in
     * `api_test.clj` is created without a description, and the assertion that depends on that -- a
     * null-valued key being dropped from the wire -- is served by the default rather than by an argument.
     */
    private fun seedCard(
        itemId: Long = CARD_ID,
        name: String = "Test Card",
        cardType: String? = CARD_TYPE_QUESTION,
        display: String? = "area",
        archived: Boolean = false,
    ) = db.putItem(
        TargetKind.CARD,
        itemId,
        ItemRecord(name = name, archived = archived, cardType = cardType, display = display),
    )

    /** Seeds a dashboard, defaulting to the fixture at `api_test.clj:16`. */
    private fun seedDashboard(
        itemId: Long = DASHBOARD_ID,
        name: String = "Test Dashboard",
        archived: Boolean = false,
    ) = db.putItem(TargetKind.DASHBOARD, itemId, ItemRecord(name = name, archived = archived))

    /** Seeds a collection, defaulting to the fixture at `api_test.clj:14`. */
    private fun seedCollection(
        itemId: Long = COLLECTION_ID,
        name: String = "Test Collection",
        archived: Boolean = false,
        remoteSynced: Boolean? = null,
        authorityLevel: String? = null,
    ) = db.putItem(
        TargetKind.COLLECTION,
        itemId,
        ItemRecord(
            name = name,
            archived = archived,
            authorityLevel = authorityLevel,
            remoteSynced = remoteSynced,
        ),
    )

    /** Seeds a document, defaulting to the fixture at `api_test.clj:170`. */
    private fun seedDocument(
        itemId: Long = DOCUMENT_ID,
        name: String = "Test Document",
        archived: Boolean = false,
    ) = db.putItem(TargetKind.DOCUMENT, itemId, ItemRecord(name = name, archived = archived))

    /** Seeds an exploration, defaulting to the fixture at `api_test.clj:209`. */
    private fun seedExploration(
        itemId: Long = EXPLORATION_ID,
        name: String = "Test Exploration",
        archived: Boolean = false,
    ) = db.putItem(TargetKind.EXPLORATION, itemId, ItemRecord(name = name, archived = archived))

    /** Seeds one item of the given target with its default fixture, and returns the id used. */
    private fun seedItem(target: TargetKind, archived: Boolean = false): Long = when (target) {
        TargetKind.CARD -> CARD_ID.also { seedCard(archived = archived) }
        TargetKind.DASHBOARD -> DASHBOARD_ID.also { seedDashboard(archived = archived) }
        TargetKind.COLLECTION -> COLLECTION_ID.also { seedCollection(archived = archived) }
        TargetKind.DOCUMENT -> DOCUMENT_ID.also { seedDocument(archived = archived) }
        TargetKind.EXPLORATION -> EXPLORATION_ID.also { seedExploration(archived = archived) }
    }

    /**
     * Inserts a bookmark row straight into the store, bypassing the API.
     *
     * The faithful equivalent of `bookmark-models` (`api_test.clj:88-117`), which issues `t2/insert!`
     * rather than driving `POST`.
     */
    private fun seedBookmark(target: TargetKind, itemId: Long) =
        db.seedBookmark(ACTING_USER_ID.toLong(), target, itemId)

    // -------------------------------------------------------------------------------------
    // Reading a response
    // -------------------------------------------------------------------------------------

    /** The parsed body of a JSON object response, with its keys in wire order. */
    private fun jsonObject(response: HostResponse): Map<String, Any?> {
        val parsed = parseBody(response)
        if (parsed !is Map<*, *>) {
            fail("Expected a JSON object body but parsed a ${describe(parsed)}: ${bodyText(response)}")
        }
        val members = LinkedHashMap<String, Any?>(parsed.size)
        parsed.forEach { (key, value) -> members[key.toString()] = value }
        return members
    }

    /** The parsed body of a JSON array of objects, in wire order. */
    private fun jsonArray(response: HostResponse): List<Map<String, Any?>> {
        val parsed = parseBody(response)
        if (parsed !is List<*>) {
            fail("Expected a JSON array body but parsed a ${describe(parsed)}: ${bodyText(response)}")
        }
        return parsed.map { element ->
            if (element !is Map<*, *>) {
                fail("Expected every array element to be a JSON object, found a ${describe(element)}.")
            }
            val members = LinkedHashMap<String, Any?>(element.size)
            element.forEach { (key, value) -> members[key.toString()] = value }
            members
        }
    }

    private fun parseBody(response: HostResponse): Any? {
        val body = response.body ?: fail(
            "The response carries no body at all, so there is nothing to parse (status ${response.status}).",
        )
        return json.readValue(body, Any::class.java)
    }

    /** The response body decoded as text, or the empty string when there is none. */
    private fun bodyText(response: HostResponse): String = response.body?.decodeToString().orEmpty()

    /** The `Content-Type` values the response emitted, or null when it emitted none. */
    private fun contentTypeOf(response: HostResponse): List<String>? =
        response.headers[HostServletResponse.CONTENT_TYPE_HEADER]

    /** The `type` of every row of a list response, in wire order. */
    private fun typesOf(response: HostResponse): List<String> =
        jsonArray(response).map { row -> stringAt(row, WIRE_KEY_TYPE) }

    /** The first row of a list response whose `type` is [type], or a failure naming what was there. */
    private fun rowOfType(response: HostResponse, type: String): Map<String, Any?> {
        val rows = jsonArray(response)
        return rows.firstOrNull { row -> row[WIRE_KEY_TYPE] == type } ?: fail(
            "No row of type '$type' in the list response; it carried ${rows.size} row(s) of type " +
                "${rows.map { row -> row[WIRE_KEY_TYPE] }}.",
        )
    }

    /** The rows of a list response whose `type` is [type]. */
    private fun rowsOfType(response: HostResponse, type: String): List<Map<String, Any?>> =
        jsonArray(response).filter { row -> row[WIRE_KEY_TYPE] == type }

    /** A member asserted to be a JSON number, returned as a `Long`. */
    private fun numberAt(members: Map<String, Any?>, key: String): Long {
        val value = members[key]
        if (value !is Number) {
            fail("'$key' must be a JSON number, found ${describe(value)} in $members.")
        }
        return value.toLong()
    }

    /** A member asserted to be a JSON string. */
    private fun stringAt(members: Map<String, Any?>, key: String): String {
        val value = members[key]
        if (value !is String) {
            fail("'$key' must be a JSON string, found ${describe(value)} in $members.")
        }
        return value
    }

    /** A nested JSON object member, for the two projections of a validation body. */
    private fun objectAt(members: Map<String, Any?>, key: String): Map<String, Any?> {
        val value = members[key]
        if (value !is Map<*, *>) {
            fail("'$key' must be a JSON object, found ${describe(value)} in $members.")
        }
        val nested = LinkedHashMap<String, Any?>(value.size)
        value.forEach { (nestedKey, nestedValue) -> nested[nestedKey.toString()] = nestedValue }
        return nested
    }

    /** A human description of a parsed JSON value, for a failure message. */
    private fun describe(value: Any?): String =
        if (value == null) "null" else value.javaClass.simpleName + " (" + value + ")"

    // =====================================================================================
    // Route resolution -- asserted directly, for all four routes
    //
    // `-route-map-handler` rewrites `:path-info` to the remainder *before* invoking the handler
    // (`handlers.clj:18-25`), so a mapping written against the absolute `/api/bookmark/...` form
    // answers 404 on every endpoint at once (AAP section 0.7.4). Each route is therefore asserted by
    // the collaborator it must reach, not by a status alone.
    // =====================================================================================

    @Test
    @DisplayName("route: GET \"/\" resolves to the list handler, which reaches the union query")
    fun getRootPathResolvesToTheListHandler() {
        val response = getBookmarks()

        assertEquals(STATUS_OK, response.status, "GET \"/\" must resolve to the list handler.")
        assertEquals(
            listOf(EVENT_CURRENT_USER_ID, "$EVENT_LIST_QUERY($ACTING_USER_ID)"),
            journal.events(),
            "The list handler resolves the principal and then asks the union query about it, and does " +
                "nothing else.",
        )
    }

    @Test
    @DisplayName("route: PUT \"/ordering\" resolves to the reorder handler, which reaches the ordering repository")
    fun putOrderingPathResolvesToTheReorderHandler() {
        val response = putOrdering(BookmarkTargets.wireNameOf(TargetKind.CARD) to CARD_ID)

        assertEquals(STATUS_NO_CONTENT, response.status, "PUT \"/ordering\" must resolve to the reorder handler.")
        assertEquals(
            listOf(ACTING_USER_ID.toLong() to listOf(BookmarkOrderingEntry("card", CARD_ID))),
            orderingRepository.calls,
            "The reorder handler must reach the ordering repository with the caller and the orderings.",
        )
    }

    @Test
    @DisplayName("route: POST \"/card/11\" resolves to the create handler with both path variables bound")
    fun postItemPathResolvesToTheCreateHandlerWithModelAndId() {
        seedCard()

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_OK, response.status, "POST \"/card/11\" must resolve to the create handler.")
        assertEquals(
            listOf(TargetKind.CARD to CARD_ID),
            facade.readArguments,
            "Both path variables must bind: the model selects the target and the id is the item id.",
        )
        assertEquals(
            listOf(
                EVENT_CURRENT_USER_ID,
                "$EVENT_CHECK_READ(CARD,$CARD_ID)",
                "$EVENT_DUPLICATE_PROBE(CARD,$CARD_ID,$ACTING_USER_ID)",
                "$EVENT_INSERT(CARD,$CARD_ID,$ACTING_USER_ID)",
                "$EVENT_READ_BACK(101)",
            ),
            journal.events(),
            "The create sequence of `api.clj:53-58`, in order and with nothing added.",
        )
    }

    @Test
    @DisplayName("route: DELETE \"/card/11\" resolves to the delete handler, which reaches the repository delete")
    fun deleteItemPathResolvesToTheDeleteHandler() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        val response = deleteBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_NO_CONTENT, response.status, "DELETE \"/card/11\" must resolve to the delete handler.")
        assertEquals(
            listOf(EVENT_CURRENT_USER_ID, "$EVENT_DELETE(CARD,$CARD_ID,$ACTING_USER_ID)"),
            journal.events(),
            "The delete handler resolves the principal and deletes by (user_id, item_id); `api.clj:64-74` " +
                "performs no permission check and no read-back.",
        )
    }

    @Test
    @DisplayName("route: the module publishes exactly the four operations the scope guard matches against")
    fun moduleOperationsArePublishedExactlyAsTheGuardMatchesThem() {
        // Held through the SPI, because that is how the host holds it: discovery yields a ModuleHandler,
        // so a prefix or an operation list that were visible only on the concrete class would be
        // invisible to the guard that matches against them.
        val module: ModuleHandler = BookmarksModule()

        assertEquals("/bookmark", module.routePrefix, "The discovery key is the route prefix.")
        assertEquals(
            setOf("GET /", "PUT /ordering", "POST $PUBLISHED_ITEM_PATH", "DELETE $PUBLISHED_ITEM_PATH"),
            module.operations.toSet(),
            "The scope guard matches a request's method and relative path against these strings, so a " +
                "typo silently changes scope granularity (AAP section 0.5.2). The two item entries must " +
                "carry their parameters' patterns: the retained router compiles the inferred regex into " +
                "the route (`src/metabase/api/macros.clj:179-205`), so a bare `{model}` or `{id}` here " +
                "would have the guard scope-check requests this module declines -- the divergence " +
                "`backend/bookmarks/PARITY.md` §10.9 records as closed by publishing them.",
        )
        assertEquals(
            module.operations.size,
            module.operations.toSet().size,
            "The published operations must be distinct; a duplicate would make the match ambiguous.",
        )
        assertEquals(4, module.operations.size, "Four operations across three paths, and no more.")
    }

    /**
     * Every request `aRequestOutsideThePublishedOperationsIsDeclined` requires the module to
     * DECLINE, as `description to (method to relative path)`.
     *
     * A table rather than lines inside the test, because it is the readable statement of what the
     * module does not own and it is read alongside `BookmarksModule.OPERATIONS` rather than
     * alongside the assertions.
     *
     * Two rules produce these rows. **Method and path**: an unpublished path, an unpublished method
     * on a published path, a literal treated as a prefix, a trailing slash, an extra segment, and
     * `HEAD`/`OPTIONS`/`TRACE` -- none of which the retained dispatch answers, since it is keyed on
     * the method and produces no 405 anywhere (`src/metabase/api/macros.clj:715-766`). **Route
     * parameter**: `defendpoint` compiles the `{model}` enum and `ms/PositiveInt`'s `:api/regex`
     * into the retained route itself (`src/metabase/api/macros.clj:179-205` via
     * `src/metabase/api/common/internal.clj:34-64`), so a request failing either pattern matches no
     * route there either. Both item operations declare that schema
     * (`src/metabase/bookmarks/api.clj:50-52`, `:66-68`), which is why `DELETE` appears beside
     * `POST` -- and `DELETE /card/007` is where the old, coarser matcher diverged furthest: it
     * answered **204**, having deleted a row (`backend/bookmarks/PARITY.md` §10.8).
     */
    private val declinedRequests: List<Pair<String, Pair<String, String>>> = listOf(
        "an unknown path under the prefix" to Pair(METHOD_GET, "/nope"),
        "an unsupported method on the item path" to Pair(METHOD_GET, itemPathOf(TargetKind.CARD, CARD_ID)),
        "an unsupported method on the ordering path" to Pair(METHOD_POST, ORDERING_PATH),
        "PATCH, which no operation publishes" to Pair("PATCH", ORDERING_PATH),
        "HEAD on the list endpoint, which GET does not serve" to Pair("HEAD", LIST_PATH),
        "OPTIONS on the list endpoint" to Pair("OPTIONS", LIST_PATH),
        "TRACE, whose echo would carry the session header back" to Pair("TRACE", LIST_PATH),
        "a literal segment is not a prefix test" to Pair(METHOD_PUT, ORDERING_PATH + "X"),
        "a trailing slash is an extra segment" to Pair(METHOD_PUT, "$ORDERING_PATH/"),
        "an extra segment below the item path" to
            Pair(METHOD_POST, itemPathOf(TargetKind.CARD, CARD_ID) + "/extra"),
        "a model outside the five target kinds" to Pair(METHOD_POST, "/bogus/$CARD_ID"),
        "a model outside the five target kinds, on DELETE" to Pair(METHOD_DELETE, "/bogus/$CARD_ID"),
        "an upper-case model, since neither regex folds case" to Pair(METHOD_POST, "/CARD/$CARD_ID"),
        "a zero id" to Pair(METHOD_POST, "/card/0"),
        "a negative id" to Pair(METHOD_POST, "/card/-1"),
        "a leading-zero id, which `[1-9]\\d*` refuses" to Pair(METHOD_POST, "/card/007"),
        "a leading-zero id, on DELETE" to Pair(METHOD_DELETE, "/card/007"),
        "a non-numeric id" to Pair(METHOD_POST, "/card/abc"),
        "a percent-encoded id, matched before any decoding" to Pair(METHOD_POST, "/card/%31"),
    )

    /**
     * A request outside the four published operations is DECLINED, and the dispatcher never sees it.
     *
     * "Outside" is method, path AND route parameter. `defendpoint` infers a Clout route regex from the
     * route-params schema and compiles the route with it (`src/metabase/api/macros.clj:179-205` and
     * `:736-737`, via `src/metabase/api/common/internal.clj:34-64`), so `Models` constrains `{model}`
     * to the five kinds and `ms/PositiveInt`'s own `:api/regex` constrains `{id}` to `[1-9]\d*`
     * (`src/metabase/util/malli/schema.clj:138-146`). A request failing either matches no retained
     * route, so the module must decline it rather than answer the 400 its controller would produce --
     * `backend/bookmarks/PARITY.md` §10.8 records that measurement on both legs and this is its
     * module-level assertion.
     *
     * `ModuleHandler.handle` returns `HostResponse?`, and `null` is the module saying it does not serve
     * this request, so the host's own routing continues past it -- compat answers `(respond nil)` and
     * nothing is synthesized. That is the retained behaviour: a `defendpoint` namespace matching neither
     * the method nor the path calls `(respond nil)` (`src/metabase/api/macros.clj:767-775`), which
     * `compojure.core/routes` (`src/metabase/api/util/handlers.clj:65-71`) carries to the next handler
     * and finally to the host's terminal `{:status 404, :body (deferred-tru "API endpoint does not
     * exist.")}` (`src/metabase/api_routes/routes.clj:150-153`), after every handler mounted between the
     * two -- `dev.api.routes` in a development build.
     *
     * This test therefore drives `BookmarksModule.handle`, not [dispatch]: the decision is the module's
     * and is taken BEFORE the `DispatcherServlet`, so a test that called the servlet directly would be
     * asserting the framework's fallback rather than the production answer. It is a real, INITIALIZED
     * module, so the decline cannot be an artefact of having no context to dispatch into.
     *
     * The two side-effect assertions are what make "the dispatcher never sees it" observable rather than
     * asserted:
     *
     *  - the facade journal stays empty, so no controller reached a collaborator;
     *  - the host `DataSource` is never asked for a connection, and this is the load-bearing one. Spring
     *    WebMVC maps `HEAD` onto a `GET` handler by default, so had `HEAD /` been dispatched the list
     *    controller would have run and the production union query would have asked this `DataSource` for
     *    a connection. A zero here is proof the request stopped at the ownership check.
     *
     * `TRACE` is in the list for the same reason at higher stakes: a dispatched `TRACE` is answered with
     * a `message/http` echo of the request, headers included, which for the host's session cookie and
     * API-key header is a disclosure the retained stack does not have. Declining before dispatch closes
     * it for every method at once instead of one method at a time.
     *
     * The control at the end is not decoration. A matcher that declined EVERYTHING would satisfy every
     * assertion above, so one request the module does own is issued to the same instance and must be
     * answered.
     */
    @Test
    @DisplayName("route: a request outside the four operations -- method, path or parameter -- is declined")
    fun aRequestOutsideThePublishedOperationsIsDeclined() {
        val declineJournal = CallJournal()
        val declineDataSource = RefusingDataSource()
        val module = BookmarksModule()

        module.init(HostServices(RecordingFacade(declineJournal), declineDataSource))
        try {
            declinedRequests.forEach { (description, request) ->
                val (method, pathInfo) = request
                assertNull(
                    module.handle(hostRequestFor(method, pathInfo)),
                    "$description ($method $pathInfo) must be declined with null so the host's routing " +
                        "continues to its own terminal 404. Any HostResponse here -- a framework 404, a 405, " +
                        "an OPTIONS advertisement or a TRACE echo -- is a status the retained stack does not " +
                        "produce for this request.",
                )
            }
            assertEquals(
                emptyList(),
                declineJournal.events(),
                "A declined request reaches no collaborator: the ownership check runs before the " +
                    "DispatcherServlet, so no controller, service or facade call can have happened.",
            )
            assertEquals(
                0,
                declineDataSource.connectionAttempts,
                "And no connection was opened. Spring maps HEAD onto a GET handler, so a dispatched " +
                    "HEAD / would have run the list controller and its production union query against this " +
                    "DataSource; zero attempts is what proves the request stopped at the ownership check.",
            )
            assertNotNull(
                module.handle(hostRequestFor(METHOD_POST, "/card/$ID_WIDER_THAN_LONG")),
                "The same instance must still ANSWER a request it owns. POST /{model}/{id} is published and " +
                    "`[1-9]\\d*` admits this id -- only `Long` does not -- so it is dispatched and answered " +
                    "with a validation failure, exactly as the retained route does. A matcher that declined " +
                    "everything, or one narrowed past the retained regex, is caught here rather than looking " +
                    "correct.",
            )
        } finally {
            module.applicationContext?.close()
        }
    }

    // =====================================================================================
    // The 31 ported assertions
    //
    // `bookmarks-test` (`api_test.clj:11`) -- rows 1-8
    // =====================================================================================

    @Test
    @DisplayName("bookmarks-test :18 -- POST collection returns the raw row carrying collection_id")
    fun postCollectionBookmarkReturnsCollectionId() {
        seedCollection()

        val response = postBookmark(TargetKind.COLLECTION, COLLECTION_ID)

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            COLLECTION_ID,
            numberAt(jsonObject(response), BookmarkRowDto.COLLECTION_ID_COLUMN),
            "`api_test.clj:18` reads :collection_id straight off the POST response, so the endpoint must " +
                "return the raw inserted row rather than a normalized result.",
        )
    }

    @Test
    @DisplayName("bookmarks-test :22 -- POST card returns the raw row carrying card_id")
    fun postCardBookmarkReturnsCardId() {
        seedCard()

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            CARD_ID,
            numberAt(jsonObject(response), BookmarkRowDto.CARD_ID_COLUMN),
            "`api_test.clj:22` reads :card_id straight off the POST response.",
        )
    }

    @Test
    @DisplayName("bookmarks-test :29 -- the card row in the list carries the display key")
    fun getCardBookmarkContainsDisplayKey() {
        seedCollection()
        seedCard()
        postBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        postBookmark(TargetKind.CARD, CARD_ID)

        val cardRow = rowOfType(getBookmarks(), BookmarkTargets.wireNameOf(TargetKind.CARD))

        assertTrue(
            cardRow.containsKey(WIRE_KEY_DISPLAY),
            "`api_test.clj:29` asserts key PRESENCE with contains?, so the NON_NULL omission is observable " +
                "behaviour: the fixture card at `api_test.clj:15` carries :display \"area\", which is why " +
                "the key is here at all.",
        )
        assertEquals("area", cardRow[WIRE_KEY_DISPLAY], "The key must carry the card's own display.")
    }

    @Test
    @DisplayName("bookmarks-test :31 -- the card row in the list carries the type key")
    fun getCardBookmarkContainsTypeKey() {
        seedCollection()
        seedCard()
        postBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        postBookmark(TargetKind.CARD, CARD_ID)

        val cardRow = rowOfType(getBookmarks(), BookmarkTargets.wireNameOf(TargetKind.CARD))

        assertTrue(cardRow.containsKey(WIRE_KEY_TYPE), "`api_test.clj:31` asserts the :type key is present.")
        assertEquals("card", cardRow[WIRE_KEY_TYPE], "It carries the bookmark's own wire type.")
    }

    @Test
    @DisplayName("bookmarks-test :33 -- POST dashboard returns the raw row carrying dashboard_id")
    fun postDashboardBookmarkReturnsDashboardId() {
        seedDashboard()

        val response = postBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            DASHBOARD_ID,
            numberAt(jsonObject(response), BookmarkRowDto.DASHBOARD_ID_COLUMN),
            "`api_test.clj:33` reads :dashboard_id straight off the POST response.",
        )
    }

    @Test
    @DisplayName("bookmarks-test :38 -- the list carries exactly the card, collection and dashboard types")
    fun getReturnsCardCollectionAndDashboardTypes() {
        seedCollection()
        seedCard()
        seedDashboard()
        postBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        postBookmark(TargetKind.CARD, CARD_ID)
        postBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        assertEquals(
            setOf("card", "collection", "dashboard"),
            typesOf(getBookmarks()).toSet(),
            "`api_test.clj:38` asserts the set of :type values is exactly these three.",
        )
    }

    @Test
    @DisplayName("bookmarks-test :42 -- after deleting the card bookmark the list carries collection and dashboard")
    fun getOmitsCardAfterCardBookmarkDeleted() {
        seedCollection()
        seedCard()
        seedDashboard()
        postBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        postBookmark(TargetKind.CARD, CARD_ID)
        postBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        assertEquals(
            STATUS_NO_CONTENT,
            deleteBookmark(TargetKind.CARD, CARD_ID).status,
            "The delete at `api_test.clj:41` answers 204.",
        )
        assertEquals(
            setOf("collection", "dashboard"),
            typesOf(getBookmarks()).toSet(),
            "`api_test.clj:42` asserts the card is gone and the other two remain.",
        )
    }

    @Test
    @DisplayName("bookmarks-test :48 -- after deleting all three bookmarks the list is empty")
    fun getReturnsNoTypesAfterAllBookmarksDeleted() {
        seedCollection()
        seedCard()
        seedDashboard()
        postBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        postBookmark(TargetKind.CARD, CARD_ID)
        postBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        deleteBookmark(TargetKind.CARD, CARD_ID)
        deleteBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        deleteBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        assertEquals(
            emptySet(),
            typesOf(getBookmarks()).toSet(),
            "`api_test.clj:48` asserts the set of :type values is empty after the deletes at :41, :46 and :47.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `bookmark-requires-only-read-perms-test` (`api_test.clj:62`) -- row 10
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("bookmark-requires-only-read-perms-test :68 -- a read-only principal may create a card bookmark")
    fun postCardBookmarkSucceedsWithCollectionReadOnlyPerms() {
        seedCard()
        facade.scriptedRead = AccessResult.Allowed

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_OK, response.status, "`api_test.clj:68` asserts a non-nil 200 response.")
        assertEquals(
            CARD_ID,
            numberAt(jsonObject(response), BookmarkRowDto.CARD_ID_COLUMN),
            "The response is the raw inserted row, so it is non-nil in the sense the retained some? asserts.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_CHECK_WRITE),
            "Read access alone suffices: the retained handler calls read-check and never can-write? " +
                "(`api.clj:53-54`, AAP section 0.9.3 C-7), which is exactly why a collection-read grant is enough.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `bookmark-card-type-tracks-current-card-type-test` (`api_test.clj:80`) -- rows 13-14
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("bookmark-card-type-tracks-current-card-type-test :84 -- card_type is the string \"question\"")
    fun getCardTypeIsQuestionForNewCard() {
        seedCard(name = "My Card", cardType = CARD_TYPE_QUESTION, display = null)
        postBookmark(TargetKind.CARD, CARD_ID)

        val rows = jsonArray(getBookmarks())

        assertEquals(1, rows.size, "One bookmark was created, so the list carries one row.")
        assertEquals(
            CARD_TYPE_QUESTION,
            stringAt(rows.first(), WIRE_KEY_CARD_TYPE),
            "`api_test.clj:84` asserts the plain lowercase string, never a keyword rendering and never an enum.",
        )
    }

    @Test
    @DisplayName(
        "bookmark-card-type-tracks-current-card-type-test :86 -- card_type becomes \"model\" with the card",
    )
    fun getCardTypeBecomesModelWhenCardTypeChanges() {
        seedCard(name = "My Card", cardType = CARD_TYPE_QUESTION, display = null)
        postBookmark(TargetKind.CARD, CARD_ID)

        db.updateItem(TargetKind.CARD, CARD_ID) { card -> card.copy(cardType = CARD_TYPE_MODEL) }

        val rows = jsonArray(getBookmarks())

        assertEquals(1, rows.size, "The bookmark survives the card's own change.")
        assertEquals(
            CARD_TYPE_MODEL,
            stringAt(rows.first(), WIRE_KEY_CARD_TYPE),
            "`api_test.clj:86` asserts the list reports the card's CURRENT type after the update at :85, " +
                "which is a property of the join rather than of the stored bookmark row.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `synced-collection-bookmark-test` (`api_test.clj:119`) -- row 15
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("synced-collection-bookmark-test :123 -- a remote-synced collection reports is_remote_synced true")
    fun getReportsIsRemoteSyncedTrueForSyncedCollection() {
        seedCollection(name = "Synced", remoteSynced = true)
        seedBookmark(TargetKind.COLLECTION, COLLECTION_ID)

        val syncedRow = jsonArray(getBookmarks()).firstOrNull { row -> row[WIRE_KEY_NAME] == "Synced" }
            ?: fail("No row named 'Synced' in the list response.")

        assertEquals(
            true,
            syncedRow[WIRE_KEY_IS_REMOTE_SYNCED],
            "`api_test.clj:123` asserts strict true?, so the value must be the JSON boolean true and not " +
                "merely something truthy.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `bookmarks-on-archived-items-test` (`api_test.clj:128`) -- row 16
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("bookmarks-on-archived-items-test :136 -- bookmarks of archived items are absent from the list")
    fun getOmitsBookmarksOfArchivedItems() {
        seedCollection(archived = true)
        seedCard(archived = true)
        seedDashboard(archived = true)
        seedBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        seedBookmark(TargetKind.CARD, CARD_ID)
        seedBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)

        assertEquals(
            emptySet(),
            typesOf(getBookmarks()).toSet(),
            "`api_test.clj:136` asserts the set of :type values is empty when all three bookmarked items " +
                "are archived; the rows exist, the archived predicate excludes them.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `bookmarks-ordering-test` (`api_test.clj:141`) -- rows 17-20
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("bookmarks-ordering-test :149 -- PUT /ordering answers 204 with a null body")
    fun putOrderingReturns204WithNullBody() {
        seedOrderingFixture()

        val response = putOrdering(
            "dashboard" to DASHBOARD_ID,
            "card" to CARD_ID,
            "collection" to COLLECTION_ID,
        )

        assertEquals(STATUS_NO_CONTENT, response.status, "`api_test.clj:150` drives :put 204.")
        assertNull(
            response.body,
            "`api_test.clj:149` asserts the body is nil, and `api/generic-204-no-content` is literally " +
                "{:status 204, :body nil} (`api/common.clj:310-312`). A null body and an empty array are " +
                "different answers, and the difference is the parity contract.",
        )
    }

    @Test
    @DisplayName("bookmarks-ordering-test :154 -- the list honours the ordering dashboard, card, collection")
    fun getHonoursOrderingDashboardCardCollection() {
        seedOrderingFixture()

        putOrdering("dashboard" to DASHBOARD_ID, "card" to CARD_ID, "collection" to COLLECTION_ID)

        assertEquals(
            listOf("dashboard", "card", "collection"),
            typesOf(getBookmarks()),
            "`api_test.clj:154` asserts the list's :type sequence is exactly the order just written.",
        )
    }

    @Test
    @DisplayName("bookmarks-ordering-test :158 -- a re-order also answers 204 with a null body")
    fun putReorderingReturns204WithNullBody() {
        seedOrderingFixture()
        putOrdering("dashboard" to DASHBOARD_ID, "card" to CARD_ID, "collection" to COLLECTION_ID)

        val response = putOrdering(
            "card" to CARD_ID,
            "collection" to COLLECTION_ID,
            "dashboard" to DASHBOARD_ID,
        )

        assertEquals(STATUS_NO_CONTENT, response.status, "`api_test.clj:159` drives :put 204 a second time.")
        assertNull(response.body, "`api_test.clj:158` asserts the re-order body is nil too.")
    }

    @Test
    @DisplayName("bookmarks-ordering-test :163 -- a re-order replaces the previous ordering rather than adding to it")
    fun getHonoursReorderingCardCollectionDashboard() {
        seedOrderingFixture()
        putOrdering("dashboard" to DASHBOARD_ID, "card" to CARD_ID, "collection" to COLLECTION_ID)

        putOrdering("card" to CARD_ID, "collection" to COLLECTION_ID, "dashboard" to DASHBOARD_ID)

        assertEquals(
            listOf("card", "collection", "dashboard"),
            typesOf(getBookmarks()),
            "`api_test.clj:163` asserts the new order, which proves the replacement REPLACES: an append " +
                "would leave the first ordering's positions in force.",
        )
        assertEquals(
            listOf(
                BookmarkOrderingEntry("card", CARD_ID),
                BookmarkOrderingEntry("collection", COLLECTION_ID),
                BookmarkOrderingEntry("dashboard", DASHBOARD_ID),
            ),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "Only the second request's rows survive; `save-ordering!` deletes every row for the caller " +
                "before inserting (`models/bookmark.clj:180-187`).",
        )
    }

    /** The three bookmarked items `bookmarks-ordering-test` establishes with `bookmark-models` at :147. */
    private fun seedOrderingFixture() {
        seedCollection()
        seedCard(display = null)
        seedDashboard()
        seedBookmark(TargetKind.COLLECTION, COLLECTION_ID)
        seedBookmark(TargetKind.CARD, CARD_ID)
        seedBookmark(TargetKind.DASHBOARD, DASHBOARD_ID)
    }

    // -------------------------------------------------------------------------------------
    // `document-bookmarks-test` (`api_test.clj:167`) -- rows 21-26
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("document-bookmarks-test :172 -- POST document returns the raw row carrying document_id")
    fun postDocumentBookmarkReturnsDocumentId() {
        seedDocument()

        val response = postBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            DOCUMENT_ID,
            numberAt(jsonObject(response), BookmarkRowDto.DOCUMENT_ID_COLUMN),
            "`api_test.clj:172` reads :document_id straight off the POST response.",
        )
    }

    @Test
    @DisplayName("document-bookmarks-test :178 -- a document row is present in the list")
    fun getIncludesDocumentBookmark() {
        seedDocument()
        postBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        assertEquals(
            1,
            rowsOfType(getBookmarks(), "document").size,
            "`api_test.clj:178` asserts a row of type \"document\" is present.",
        )
    }

    @Test
    @DisplayName("document-bookmarks-test :179 -- the document row carries the document's name")
    fun getDocumentBookmarkCarriesDocumentName() {
        seedDocument(name = "Test Document")
        postBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        assertEquals(
            "Test Document",
            stringAt(rowOfType(getBookmarks(), "document"), WIRE_KEY_NAME),
            "`api_test.clj:179` asserts the joined document's name reaches the wire.",
        )
    }

    @Test
    @DisplayName("document-bookmarks-test :180 -- the document row carries the document's item_id")
    fun getDocumentBookmarkCarriesDocumentItemId() {
        seedDocument()
        postBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        val row = rowOfType(getBookmarks(), "document")

        assertEquals(
            DOCUMENT_ID,
            numberAt(row, WIRE_KEY_ITEM_ID),
            "`api_test.clj:180` asserts :item_id is the document's own id.",
        )
        assertEquals(
            "document-$DOCUMENT_ID",
            stringAt(row, WIRE_KEY_ID),
            "The compound id is \"<type>-<item_id>\" of the very same row.",
        )
    }

    @Test
    @DisplayName("document-bookmarks-test :183 -- no document row remains after the document bookmark is deleted")
    fun getOmitsDocumentAfterDocumentBookmarkDeleted() {
        seedDocument()
        postBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        assertEquals(
            STATUS_NO_CONTENT,
            deleteBookmark(TargetKind.DOCUMENT, DOCUMENT_ID).status,
            "The delete at `api_test.clj:182` answers 204.",
        )
        assertEquals(
            emptyList(),
            rowsOfType(getBookmarks(), "document"),
            "`api_test.clj:183` asserts no \"document\" rows remain.",
        )
    }

    @Test
    @DisplayName("document-bookmarks-test :192 -- a document takes part in the ordering, ahead of a card")
    fun getHonoursOrderingIncludingDocument() {
        seedDocument()
        seedCard(display = null)
        seedBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)
        seedBookmark(TargetKind.CARD, CARD_ID)

        putOrdering("document" to DOCUMENT_ID, "card" to CARD_ID)

        assertEquals(
            listOf("document", "card"),
            typesOf(getBookmarks()),
            "`api_test.clj:192` asserts the mixed-type order is exactly [\"document\" \"card\"].",
        )
    }

    // -------------------------------------------------------------------------------------
    // `document-bookmarks-archived-test` (`api_test.clj:195`) -- row 27
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("document-bookmarks-archived-test :203 -- an archived document's bookmark is absent from the list")
    fun getOmitsBookmarkOfArchivedDocument() {
        seedDocument(name = "Archived Document", archived = true)
        seedBookmark(TargetKind.DOCUMENT, DOCUMENT_ID)

        assertEquals(
            emptyList(),
            rowsOfType(getBookmarks(), "document"),
            "`api_test.clj:203` asserts no \"document\" rows for a bookmarked archived document.",
        )
    }

    // -------------------------------------------------------------------------------------
    // `exploration-bookmarks-test` (`api_test.clj:206`) -- rows 28-33
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("exploration-bookmarks-test :211 -- POST exploration returns the raw row carrying exploration_id")
    fun postExplorationBookmarkReturnsExplorationId() {
        seedExploration()

        val response = postBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            EXPLORATION_ID,
            numberAt(jsonObject(response), BookmarkRowDto.EXPLORATION_ID_COLUMN),
            "`api_test.clj:211` reads :exploration_id straight off the POST response.",
        )
    }

    @Test
    @DisplayName("exploration-bookmarks-test :217 -- an exploration row is present in the list")
    fun getIncludesExplorationBookmark() {
        seedExploration()
        postBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        assertEquals(
            1,
            rowsOfType(getBookmarks(), "exploration").size,
            "`api_test.clj:217` asserts a row of type \"exploration\" is present.",
        )
    }

    @Test
    @DisplayName("exploration-bookmarks-test :218 -- the exploration row carries the exploration's name")
    fun getExplorationBookmarkCarriesExplorationName() {
        seedExploration(name = "Test Exploration")
        postBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        assertEquals(
            "Test Exploration",
            stringAt(rowOfType(getBookmarks(), "exploration"), WIRE_KEY_NAME),
            "`api_test.clj:218` asserts the joined exploration's name reaches the wire.",
        )
    }

    @Test
    @DisplayName("exploration-bookmarks-test :219 -- the exploration row carries the exploration's item_id")
    fun getExplorationBookmarkCarriesExplorationItemId() {
        seedExploration()
        postBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        val row = rowOfType(getBookmarks(), "exploration")

        assertEquals(
            EXPLORATION_ID,
            numberAt(row, WIRE_KEY_ITEM_ID),
            "`api_test.clj:219` asserts :item_id is the exploration's own id.",
        )
        assertEquals(
            "exploration-$EXPLORATION_ID",
            stringAt(row, WIRE_KEY_ID),
            "The compound id is \"<type>-<item_id>\" of the very same row.",
        )
    }

    @Test
    @DisplayName("exploration-bookmarks-test :222 -- no exploration row remains after its bookmark is deleted")
    fun getOmitsExplorationAfterExplorationBookmarkDeleted() {
        seedExploration()
        postBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        assertEquals(
            STATUS_NO_CONTENT,
            deleteBookmark(TargetKind.EXPLORATION, EXPLORATION_ID).status,
            "The delete at `api_test.clj:221` answers 204.",
        )
        assertEquals(
            emptyList(),
            rowsOfType(getBookmarks(), "exploration"),
            "`api_test.clj:222` asserts no \"exploration\" rows remain.",
        )
    }

    @Test
    @DisplayName("exploration-bookmarks-test :231 -- an exploration takes part in the ordering, ahead of a card")
    fun getHonoursOrderingIncludingExploration() {
        seedExploration()
        seedCard(display = null)
        seedBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)
        seedBookmark(TargetKind.CARD, CARD_ID)

        putOrdering("exploration" to EXPLORATION_ID, "card" to CARD_ID)

        assertEquals(
            listOf("exploration", "card"),
            typesOf(getBookmarks()),
            "`api_test.clj:231` asserts the mixed-type order is exactly [\"exploration\" \"card\"].",
        )
    }

    // -------------------------------------------------------------------------------------
    // `exploration-bookmarks-archived-test` (`api_test.clj:234`) -- row 34
    // -------------------------------------------------------------------------------------

    @Test
    @DisplayName("exploration-bookmarks-archived-test :242 -- an archived exploration's bookmark is absent")
    fun getOmitsBookmarkOfArchivedExploration() {
        seedExploration(name = "Archived Exploration", archived = true)
        seedBookmark(TargetKind.EXPLORATION, EXPLORATION_ID)

        assertEquals(
            emptyList(),
            rowsOfType(getBookmarks(), "exploration"),
            "`api_test.clj:242` asserts no \"exploration\" rows for a bookmarked archived exploration.",
        )
    }

    // =====================================================================================
    // Failure contracts -- obligations the retained suite leaves entirely unstated
    //
    // All 42 round trips in `api_test.clj` assert a success status, so nothing in it constrains any
    // error shape. Every body below is a captured one: the three frozen plain-text bodies, and the
    // Malli-shaped validation body with its `describe` leaves, its humanized messages and its
    // `, received: ` clause. Nothing is invented and no assertion is weakened to fit a guess.
    //
    // ROUTE-PARAMETER VALIDATION IS ASSERTED THROUGH `dispatch`, AND THAT IS THE POINT.
    // `dispatch` drives the production `DispatcherServlet` directly. `POST /bogus/1`, `/card/0` and
    // `/card/abc` therefore reach the controller here, whereas the SAME requests arriving through
    // `BookmarksModule.handle` are DECLINED before the dispatcher -- because `defendpoint` compiles
    // the `{model}` enum and `ms/PositiveInt`'s `:api/regex` into the retained route itself
    // (`src/metabase/api/macros.clj:179-205`, `src/metabase/api/common/internal.clj:34-64`), so the
    // retained stack declines them too and the host answers its own 404
    // (`backend/bookmarks/PARITY.md` §10.8, asserted cross-leg in `BookmarkDifferentialResponseTest`).
    //
    // The envelope below is still live production behaviour and is still the right thing to assert at
    // this layer. It is what an `{id}` the route ADMITS but no `Long` can hold receives -- measured
    // identical on both legs -- and it is the port of a Malli schema that is equally unreachable
    // through the retained router. `aRequestOutsideThePublishedOperationsIsDeclined` above asserts the
    // decline through the module. Neither assertion may be "reconciled" by deleting the other: they
    // describe two different layers, exactly as the retained implementation does.
    // =====================================================================================

    @TestFactory
    @DisplayName("failure: a duplicate create is 400 'Bookmark already exists' for every one of the five targets")
    fun duplicateCreateIsRejectedForEveryTargetWithTheFrozenBody(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("duplicate create: " + BookmarkTargets.wireNameOf(target)) {
                resetCollaborators()
                val itemId = seedItem(target)
                seedBookmark(target, itemId)

                val response = postBookmark(target, itemId)

                assertEquals(
                    STATUS_BAD_REQUEST,
                    response.status,
                    "The pre-insert existence check runs for every target (`api.clj:55-57`).",
                )
                assertEquals(BODY_DUPLICATE, bodyText(response), "The frozen duplicate-create body.")
                assertEquals(
                    listOf(HostServletResponse.TEXT_PLAIN_CONTENT_TYPE),
                    contentTypeOf(response),
                    "A plain-text body, so the text arrives unquoted rather than wrapped in JSON.",
                )
            }
        }

    @Test
    @DisplayName("failure: an unknown model is 400 with the captured Malli enum body, before the handler body runs")
    fun invalidModelIsRejectedWithTheCapturedMalliEnumBody() {
        val response = dispatch(METHOD_POST, "/bogus/$CARD_ID")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(
            mapOf("model" to DESCRIBE_MODELS_ENUM),
            objectAt(body, WIRE_KEY_ERRORS),
            "The `errors` leaf is the schema's describe string: bare names, comma-separated, unquoted.",
        )
        assertEquals(
            mapOf("model" to listOf(MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "\"bogus\"")),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "The `specific-errors` leaf is the humanized message -- each member double-quoted, `or` " +
                "before the last -- with the received clause appended.",
        )
        assertEquals(
            emptyList(),
            journal.events(),
            "Malli rejects the route parameters before the handler body runs (`api.clj:50-52`), so no " +
                "collaborator may be reached -- not even the identity lookup.",
        )
    }

    @Test
    @DisplayName("failure: a non-positive id is 400 with the captured PositiveInt body")
    fun nonPositiveIdIsRejectedWithTheCapturedPositiveIntBody() {
        val response = dispatch(METHOD_POST, "/card/0")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(mapOf("id" to DESCRIBE_POSITIVE_INT), objectAt(body, WIRE_KEY_ERRORS))
        assertEquals(
            mapOf("id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "0")),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "A numeric route parameter is reported as the number it parsed to, unquoted.",
        )
        assertEquals(emptyList(), journal.events(), "Rejected before the handler body runs.")
    }

    @Test
    @DisplayName("failure: a non-integer id is 400 with the captured PositiveInt body and the raw value quoted")
    fun nonIntegerIdIsRejectedWithTheCapturedPositiveIntBody() {
        val response = dispatch(METHOD_POST, "/card/abc")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        assertEquals(
            mapOf("id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "\"abc\"")),
            objectAt(jsonObject(response), WIRE_KEY_SPECIFIC_ERRORS),
            "A route parameter that is not a number at all is reported quoted, as the string it was.",
        )
    }

    @Test
    @DisplayName("failure: an invalid model and an invalid id aggregate into one validation body, model first")
    fun anInvalidModelAndAnInvalidIdAggregateIntoOneValidationBody() {
        val response = dispatch(METHOD_POST, "/bogus/0")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(
            listOf("model", "id"),
            objectAt(body, WIRE_KEY_ERRORS).keys.toList(),
            "Both failures are reported by ONE exception, in the schema's own parameter order.",
        )
        assertEquals(
            mapOf("model" to DESCRIBE_MODELS_ENUM, "id" to DESCRIBE_POSITIVE_INT),
            objectAt(body, WIRE_KEY_ERRORS),
        )
        assertEquals(
            mapOf(
                "model" to listOf(MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "\"bogus\""),
                "id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "0"),
            ),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
        )
    }

    @Test
    @DisplayName("failure: the validation body carries exactly the errors and specific-errors keys")
    fun theValidationBodyCarriesExactlyTheErrorsAndSpecificErrorsKeys() {
        val response = dispatch(METHOD_POST, "/bogus/$CARD_ID")

        assertEquals(
            setOf(WIRE_KEY_SPECIFIC_ERRORS, WIRE_KEY_ERRORS),
            jsonObject(response).keys,
            "Exactly two top-level keys, no more and no fewer, and the hyphen in 'specific-errors' " +
                "survives verbatim because the module's Jackson configuration sets no naming strategy.",
        )
        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            contentTypeOf(response),
            "A validation failure answers with a JSON object, unlike the three plain-text refusals.",
        )
    }

    @Test
    @DisplayName("failure: an absent target is 404 with the generic not-found body")
    fun anAbsentTargetIsFourZeroFourWithTheGenericNotFoundBody() {
        seedCard()
        facade.scriptedRead = AccessResult.NotFound

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_NOT_FOUND, response.status)
        assertEquals(
            BODY_NOT_FOUND,
            bodyText(response),
            "`check-404` throws the generic 404 (`api/common.clj:264-265`); the rendered text carries a " +
                "single full stop and no interpolation.",
        )
        assertEquals(listOf(HostServletResponse.TEXT_PLAIN_CONTENT_TYPE), contentTypeOf(response))
    }

    @Test
    @DisplayName("failure: a denied target is 403 with the generic permission-denied body")
    fun aDeniedTargetIsFourZeroThreeWithTheGenericForbiddenBody() {
        seedCard()
        facade.scriptedRead = AccessResult.Denied

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_FORBIDDEN, response.status)
        assertEquals(
            BODY_FORBIDDEN,
            bodyText(response),
            "`check-403` throws the generic 403 (`api/common.clj:282-283`); the doubled apostrophe there " +
                "is ICU escaping, so the rendered text carries a single one.",
        )
        assertEquals(listOf(HostServletResponse.TEXT_PLAIN_CONTENT_TYPE), contentTypeOf(response))
    }

    @Test
    @DisplayName("failure: NotFound is answered before any duplicate probe, so 404 wins over 400")
    fun notFoundIsDecidedBeforeTheDuplicateAnswer() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)
        facade.scriptedRead = AccessResult.NotFound

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(
            STATUS_NOT_FOUND,
            response.status,
            "A duplicate bookmark already exists, and the answer is still 404: `read-check` runs " +
                "`check-404` at `api/common.clj:338` before anything else the handler body does.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_DUPLICATE_PROBE),
            "The repository must not be consulted once the target is absent.",
        )
    }

    @Test
    @DisplayName("failure: Denied is answered before any duplicate probe, so 403 wins over 400")
    fun deniedIsDecidedBeforeTheDuplicateAnswer() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)
        facade.scriptedRead = AccessResult.Denied

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(
            STATUS_FORBIDDEN,
            response.status,
            "`check-403` at `api/common.clj:340` runs before the handler body, so it outranks the " +
                "duplicate 400 as well.",
        )
        assertEquals(0, journal.countOf(EVENT_DUPLICATE_PROBE))
    }

    @Test
    @DisplayName("failure: a rejected collection content check is 400 carrying the original message verbatim")
    fun collectionContentRejectionIsFourHundredWithTheOriginalMessage() {
        seedCollection()
        facade.scriptedContent = ContentCheck.Rejected(CONTENT_REJECTION_MESSAGE)

        val response = postBookmark(TargetKind.COLLECTION, COLLECTION_ID)

        assertEquals(
            STATUS_BAD_REQUEST,
            response.status,
            "The enterprise implementation throws ex-info with :status-code 400, so this is a 400 and not " +
                "a 403 -- folding it into the permission result would have lost both the status and the text.",
        )
        assertEquals(
            CONTENT_REJECTION_MESSAGE,
            bodyText(response),
            "The message is propagated from ex-message, never matched against a known set and never " +
                "read from ex-data, which carries only the status.",
        )
        assertEquals(listOf(HostServletResponse.TEXT_PLAIN_CONTENT_TYPE), contentTypeOf(response))
        assertEquals(
            listOf(COLLECTION_ID),
            facade.contentArguments,
            "The operation is asked about the collection id alone; the content type is fixed at this call " +
                "site and never crosses the boundary.",
        )
    }

    @TestFactory
    @DisplayName("failure: the collection content validation runs for the collection target and for no other")
    fun theContentValidationRunsForCollectionTargetsOnly(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("content validation: " + BookmarkTargets.wireNameOf(target)) {
                resetCollaborators()
                val itemId = seedItem(target)

                assertEquals(STATUS_OK, postBookmark(target, itemId).status)

                val expected = if (target == TargetKind.COLLECTION) listOf(itemId) else emptyList()
                assertEquals(
                    expected,
                    facade.contentArguments,
                    "`check-allowed-content` is hooked onto :model/CollectionBookmark alone " +
                        "(`models/bookmark.clj:189-195`), so the other four targets must never reach it.",
                )
            }
        }

    @Test
    @DisplayName("failure: the POST row carries exactly four members, numeric ids and a string timestamp")
    fun thePostRowCarriesExactlyFourMembersWithNumericIdsAndAStringTimestamp() {
        seedCard()

        val body = jsonObject(postBookmark(TargetKind.CARD, CARD_ID))

        assertEquals(
            setOf(WIRE_KEY_ID, WIRE_KEY_USER_ID, BookmarkRowDto.CARD_ID_COLUMN, WIRE_KEY_CREATED_AT),
            body.keys,
            "The raw inserted row is the surrogate id, the owner, the ONE item-id column of this target " +
                "and the timestamp -- and nothing else. Parity is on the whole key set, not merely on the " +
                "presence of `id` that `bookmark.ts:30-35` consumes.",
        )
        assertEquals(101L, numberAt(body, WIRE_KEY_ID), "The surrogate key, as a JSON number.")
        assertEquals(ACTING_USER_ID.toLong(), numberAt(body, WIRE_KEY_USER_ID), "The owner, as a JSON number.")
        assertEquals(
            CARD_ID,
            numberAt(body, BookmarkRowDto.CARD_ID_COLUMN),
            "The item id is a JSON number: the `card_id?: string` annotation at " +
                "`metabase-types/api/bookmark.ts:24` is stale and is not the authority.",
        )
        assertEquals(
            "2026-05-01T12:00:00Z",
            stringAt(body, WIRE_KEY_CREATED_AT),
            "A zoned column renders as an ISO-8601 STRING with its offset, which is what the retained " +
                "response carries.",
        )
    }

    @Test
    @DisplayName("failure: DELETE answers 204 with an empty body whether or not a row matched")
    fun deleteAnswersTwoZeroFourWhetherOrNotARowMatched() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        val matched = deleteBookmark(TargetKind.CARD, CARD_ID)
        val unmatched = deleteBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(STATUS_NO_CONTENT, matched.status, "A row matched, and the answer is 204.")
        assertEquals(STATUS_NO_CONTENT, unmatched.status, "No row matched, and the answer is still 204.")
        assertNull(matched.body, "The 204 body is null, not an empty array (`api/common.clj:310-312`).")
        assertNull(unmatched.body, "Likewise when nothing was deleted.")
        assertEquals(
            2,
            journal.countOf(EVENT_DELETE),
            "Both requests reached the repository; the row count it reported was never inspected.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_CHECK_READ),
            "`api.clj:64-74` performs NO permission check on delete; the statement is scoped by user_id " +
                "instead. Adding one would change observable behaviour (AAP section 0.9.3 C-7).",
        )
    }

    @Test
    @DisplayName("failure: no endpoint ever asks the facade for write access")
    fun noEndpointEverAsksTheFacadeForWriteAccess() {
        seedCard()

        postBookmark(TargetKind.CARD, CARD_ID)
        getBookmarks()
        putOrdering("card" to CARD_ID)
        deleteBookmark(TargetKind.CARD, CARD_ID)
        dispatch(METHOD_POST, "/bogus/$CARD_ID")

        assertEquals(
            0,
            journal.countOf(EVENT_CHECK_WRITE),
            "`can-write?` is never invoked by any /api/bookmark code path. The boundary declares the " +
                "operation because the request named it, and the parity matrix asserts it, but the port " +
                "reproduces the current enforcement exactly -- including its absence (AAP section 0.9.3 C-7).",
        )
    }

    @Test
    @DisplayName("failure: an empty orderings list reaches the repository as an empty replacement")
    fun anEmptyOrderingsListReachesTheRepositoryAsAnEmptyReplacement() {
        seedOrderingFixture()
        putOrdering("card" to CARD_ID)

        val response = dispatch(METHOD_PUT, ORDERING_PATH, "{\"orderings\":[]}")

        assertEquals(STATUS_NO_CONTENT, response.status, "An empty list is a valid replacement, not a failure.")
        assertNull(response.body)
        assertEquals(
            ACTING_USER_ID.toLong() to emptyList(),
            orderingRepository.calls.last(),
            "The repository is asked to replace with nothing, which is its documented no-insert path: the " +
                "delete still happens and no row is written. The two separately committed transactions " +
                "that implement it are asserted against a real engine in backend/module-verification.",
        )
        assertEquals(
            emptyList(),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "The previously written ordering is gone, which is what makes the delete observable.",
        )
    }

    @Test
    @DisplayName("failure: a missing orderings key is 400 with the captured missing-required-key body")
    fun aMissingOrderingsKeyIsTranslatedIntoTheMalliMissingKeyBody() {
        val response = dispatch(METHOD_PUT, ORDERING_PATH, "{}")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(mapOf("orderings" to DESCRIBE_ORDERINGS), objectAt(body, WIRE_KEY_ERRORS))
        assertEquals(
            mapOf("orderings" to listOf(MESSAGE_MISSING_REQUIRED_KEY + RECEIVED_CLAUSE + "nil")),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "An absent key is reported as `missing required key`, distinct from a present-but-wrong value.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "The body never bound, so nothing reached the repository.",
        )
    }

    /**
     * A value of the wrong shape is `invalid type`, and it names the value the CALLER SENT.
     *
     * `{"orderings":"nope"}` never binds, so it arrives as `HttpMessageNotReadableException` with no
     * value attached -- Jackson carries one only on `InvalidFormatException`. The retained
     * implementation renders `invalid type, received: "nope"` because it validates the decoded body
     * and prints the value with `pr-str` (`src/metabase/api/macros.clj:400-426`,
     * `src/metabase/util/malli.cljc:23-27`), so the advice recovers the value from the buffered
     * request body that `servlet/HostServletRequest` publishes. Reported as `nil` until this
     * checkpoint; `backend/bookmarks/PARITY.md` §10.5 records the closure and
     * `BookmarkDifferentialResponseTest` holds the two legs to equality on it.
     */
    @Test
    @DisplayName("failure: an orderings value of the wrong type is 400, naming the value the caller sent")
    fun anOrderingsValueOfTheWrongTypeIsTranslatedIntoTheMalliInvalidTypeBody() {
        val response = dispatch(METHOD_PUT, ORDERING_PATH, "{\"orderings\":\"nope\"}")

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(mapOf("orderings" to DESCRIBE_ORDERINGS), objectAt(body, WIRE_KEY_ERRORS))
        assertEquals(
            mapOf("orderings" to listOf(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "\"nope\"")),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "A value of the wrong shape is reported as `invalid type` at the same path, which is the one " +
                "translation path the unreadable-body handler feeds -- and the value is the string that " +
                "was submitted, quoted as `pr-str` quotes one. This expectation was `nil` until the " +
                "submitted document became the source of the value (QA F4-3); the retained leg was " +
                "measured answering `invalid type, received: \"nope\"` all along.",
        )
        assertEquals(0, journal.countOf(EVENT_REPLACE_ORDERING))
    }

    /**
     * The submitted value and its PRESENCE are reported, for every shape a `PUT /ordering` body can
     * carry them in.
     *
     * ## What this measures
     *
     * `mu/humanize-include-value` appends `, received: <pr-str of the value>`
     * (`src/metabase/util/malli.cljc:23-27`), and the value it prints is the DECODED JSON value at
     * the failing path -- with keywordized map keys, JSON's own types intact, and an explicit `null`
     * distinguishable from a key that was never sent. Spring's binder keeps none of that: `@NotNull`
     * fires identically for an absent key and an explicit `null`, a number sent for a `String` member
     * arrives coerced, and a container given a scalar or an integer beyond `Long` carries no value at
     * all. Ten divergences were measured from that (QA F4-3), and each row below is one of them, with
     * the expectation set to the value measured on the RETAINED leg rather than to what this module
     * used to answer.
     *
     * Two rows are extensions rather than measurements, and are marked as such: the nested container
     * and the escaped string exercise the renderer's recursion, which no measured case reaches.
     * Multi-entry objects are deliberately absent -- the retained decoder's map iteration order is an
     * array-map's insertion order only while a map is small, so a two-entry expectation would pin
     * something the retained implementation does not guarantee. Every measured case is single-entry.
     *
     * ## Why one table
     *
     * The ten travel two different translation paths -- three through bean validation, seven through
     * the unreadable-body handler -- and the point is that the ANSWER does not depend on which. A
     * table makes that visible and makes a regression on one path impossible to mistake for a
     * localized failure. All of them run through the production dispatch route, because the presence
     * and the value are recovered from the request the adapter published and no shortcut carries one.
     */
    @Test
    @DisplayName("failure: the submitted value and its presence are recovered from the body, in every shape")
    fun theSubmittedValueAndItsPresenceAreRecoveredFromTheSubmittedBody() {
        val cases: List<Triple<String, String, Map<String, Any?>>> = listOf(
            // 1. An explicit null container. Present, so the container's own message -- not the
            //    absent-key text `@NotNull` alone would have produced.
            Triple(
                "an explicit null orderings",
                """{"orderings":null}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "nil"),
            ),
            // 2. An explicit null member. Present, so the member's own message.
            Triple(
                "an explicit null item_id",
                """{"orderings":[{"type":"card","item_id":null}]}""",
                atElementMember("item_id", DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "nil"),
            ),
            // 3. The same, one member across.
            Triple(
                "an explicit null type",
                """{"orderings":[{"type":null,"item_id":1}]}""",
                atElementMember("type", MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "nil"),
            ),
            // 4-5. A number and a boolean sent for a `String` member. Jackson coerces both into the
            //      binder, so `getRejectedValue()` reports `"7"` and `"true"`; the document reports
            //      the JSON types, unquoted, which is what the retained decoder produced.
            Triple(
                "a number sent as a type",
                """{"orderings":[{"type":7,"item_id":1}]}""",
                atElementMember("type", MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "7"),
            ),
            Triple(
                "a boolean sent as a type",
                """{"orderings":[{"type":true,"item_id":1}]}""",
                atElementMember("type", MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "true"),
            ),
            // 6-8. A container given a scalar, then an object. No Jackson exception carries any of
            //      these values, so all three reported `nil` before the document was consulted.
            Triple(
                "a string sent as the orderings container",
                """{"orderings":"nope"}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "\"nope\""),
            ),
            Triple(
                "an empty object sent as the orderings container",
                """{"orderings":{}}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "{}"),
            ),
            Triple(
                "a populated object sent as the orderings container",
                """{"orderings":{"a":1}}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "{:a 1}"),
            ),
            // 9. An array where an element map belongs: reported at the ELEMENT's path, so the leaf
            //    is a message list one array level deep rather than a member map.
            Triple(
                "an array sent as an ordering element",
                """{"orderings":[[1,2]]}""",
                atElement(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "[1 2]"),
            ),
            // 10. Beyond `Long`. The coercion failure carries no value, and the retained rendering is
            //     BARE digits: the decoder yields `java.math.BigInteger`, which has no `print-method`
            //     of its own, so Clojure's `N` suffix -- which belongs to `clojure.lang.BigInt` --
            //     never appears.
            Triple(
                "an item_id beyond Long",
                """{"orderings":[{"type":"card","item_id":99999999999999999999}]}""",
                atElementMember(
                    "item_id",
                    DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "99999999999999999999",
                ),
            ),
            // Extensions, not measured cases: the renderer's recursion and its escape set. Derived
            // from `pr-str`'s rules rather than from a captured retained body, and marked so.
            Triple(
                "a nested container sent as the orderings container (extension)",
                """{"orderings":{"a":[1,{"b":null}]}}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "{:a [1 {:b nil}]}"),
            ),
            Triple(
                "a string needing escapes sent as the orderings container (extension)",
                """{"orderings":"x\"y\nz"}""",
                atOrderings(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + "\"x\\\"y\\nz\""),
            ),
        )

        cases.forEach { (label, json, expected) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, json)

            assertEquals(STATUS_BAD_REQUEST, response.status, "$label must be a 400.")
            assertEquals(
                expected,
                objectAt(jsonObject(response), WIRE_KEY_SPECIFIC_ERRORS),
                "$label: the humanized message must name the value the body carried, at the path it " +
                    "carried it, and must reserve `missing required key` for a key that is genuinely " +
                    "absent.",
            )
        }

        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "Not one of these bodies bound, so none of them may have reached the repository.",
        )
        assertEquals(
            emptyList(),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "And no ordering row exists afterwards.",
        )
    }

    /**
     * An absent key keeps the absent-key message, at all three levels — the control for the table
     * above.
     *
     * `missing required key` is now reserved for a key the submitted document does not carry, so the
     * cases that must KEEP it need asserting as explicitly as the ones that had to lose it: a fix
     * that reported every failure as a wrong value would satisfy all ten rows above and break these
     * three, which the retained implementation answers with the absent-key text.
     */
    @Test
    @DisplayName("failure: a genuinely absent key keeps the missing-required-key message at every level")
    fun aGenuinelyAbsentKeyKeepsTheMissingRequiredKeyMessage() {
        val absent: String = MESSAGE_MISSING_REQUIRED_KEY + RECEIVED_CLAUSE + "nil"
        val cases: List<Triple<String, String, Map<String, Any?>>> = listOf(
            Triple("an absent orderings key", "{}", atOrderings(absent)),
            Triple(
                "an absent item_id key",
                """{"orderings":[{"type":"card"}]}""",
                atElementMember("item_id", absent),
            ),
            Triple(
                "an absent type key",
                """{"orderings":[{"item_id":1}]}""",
                atElementMember("type", absent),
            ),
        )

        cases.forEach { (label, json, expected) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, json)

            assertEquals(STATUS_BAD_REQUEST, response.status, "$label must be a 400.")
            assertEquals(
                expected,
                objectAt(jsonObject(response), WIRE_KEY_SPECIFIC_ERRORS),
                "$label must report `missing required key` with a `nil` value: the document was read " +
                    "and does not carry the key, which is the one condition that message describes.",
            )
        }

        assertEquals(0, journal.countOf(EVENT_REPLACE_ORDERING), "No absent-key body may write.")
    }

    /**
     * A top-level NON-OBJECT body is refused at the ROOT — QA Issue 1.
     *
     * ## What diverged, and why the envelope changes JSON type
     *
     * The retained body arm is `(let [params (or params {})] …)` followed by validation against
     * `[:map [:orderings BookmarkOrderings]]` (`src/metabase/api/macros.clj:399-425`,
     * `src/metabase/bookmarks/api.clj:84-85`). A body that decoded successfully and is not a map
     * survives the `or`, so the map schema refuses the WHOLE value: the failing path is empty, and at
     * an empty path `me/humanize` with `{:wrap mu/humanize-include-value}` returns a top-level VECTOR
     * of message strings rather than a map keyed by anything, while `invalid-params-errors` reduces
     * over the same empty path and leaves `errors` as `{}`. So both top-level values change JSON type
     * relative to every other validation body this endpoint produces — an array where the rest carry an
     * object, and an empty object where the rest carry a describe string — and AAP §0.10.2 compares
     * the JSON type of every value by direct equality.
     *
     * The ported side reported an absent `orderings` key instead. Jackson raises its
     * `MismatchedInputException` at the root for such a body, so its reference chain is empty,
     * `jacksonCauseOf` answered `null`, and the translation fell through to
     * `missingOrderingsFailure()`. `backend/bookmarks/PARITY.md` §10.15 records the closure and the
     * measured retained bodies; `web/BookmarkExceptionHandler.BookmarkValidationErrors.rootRefusalOf`
     * is what decides it now, from the submitted document and before Jackson's diagnostics are
     * consulted, because the retained answer is a property of the decoded body rather than of the
     * binding failure.
     *
     * ## Every expectation here is a measured retained body
     *
     * Captured on a running retained instance (`-Dmb.bookmarks.impl=clojure`) rather than derived: the
     * `, received: …` clause is `pr-str` over the decoded value, so a JSON array renders as a Clojure
     * vector with SPACE-separated elements, an object as a map with KEYWORDIZED keys and `, `-separated
     * entries, a string quoted, and `nil` for a JSON null element. The empty array is the row
     * `web/dto/ReorderRequest`'s own table has documented all along.
     *
     * The non-finite form `1e400` is deliberately absent. In production compat re-encodes the
     * host-decoded body with the host's own encoder, which writes a non-finite `Double` as the JSON
     * STRING `"Infinity"`, so the module never sees a number there — a seam fact this class cannot
     * reproduce, since it hands the dispatcher the literal bytes. It is measured and recorded where it
     * is observable, `backend/bookmarks/PARITY.md` §10.14.
     *
     * The four STRING rows are present and are the converse case: this class proves the module answers
     * them correctly, and in production it is never asked, because the seam forwards a host-decoded
     * `String` as its raw characters — `str` without quotes, and nothing at all for `""`. So thirteen of
     * these seventeen rows are also full-response equality rows in the differential harness and these
     * four are not; `backend/bookmarks/PARITY.md` §10.16 records that divergence, its one-line fix in
     * `clojure-compat`, and the four cases that pin both legs until it lands. They are asserted here
     * rather than dropped because the rendering is the module's to get right either way, and it is
     * already right.
     */
    @Test
    @DisplayName("failure: a top-level non-object body is 400 refused at the root, with specific-errors as an array")
    fun aTopLevelNonObjectBodyIsRefusedAtTheRoot() {
        val cases: List<Triple<String, String, String>> = listOf(
            // The five shapes QA named, in the order the finding names them.
            Triple(
                "an array of ordering objects",
                """[{"type":"card","item_id":1}]""",
                """[{:type "card", :item_id 1}]""",
            ),
            Triple("a string", "\"str\"", "\"str\""),
            Triple("a number", "42", "42"),
            Triple("the boolean true", "true", "true"),
            Triple(
                "a nested array",
                """[[{"type":"card","item_id":1}]]""",
                """[[{:type "card", :item_id 1}]]""",
            ),
            // The empty array `web/dto/ReorderRequest`'s measured-baseline table already carried, and
            // which is the one shape a reader is most likely to expect to be a 204 — it is a 204 only
            // as `{"orderings":[]}`, never as the whole body.
            Triple("an empty array", "[]", "[]"),
            // Renderer coverage at the root, each a measured retained rendering: an array of scalars,
            // an array carrying a JSON null, an object inside an array whose key is not a readable
            // keyword, a float, a negative integer, an integer beyond `Long`, and the two scalars a
            // reader is most likely to assume are falsey and which Clojure reads as TRUTHY.
            Triple("an array of scalars", "[1,2]", "[1 2]"),
            Triple("an array carrying a JSON null", "[null]", "[nil]"),
            Triple(
                "an array of two ordering objects",
                """[{"type":"card","item_id":1},{"type":"dashboard","item_id":2}]""",
                """[{:type "card", :item_id 1} {:type "dashboard", :item_id 2}]""",
            ),
            Triple(
                "an array of an object with an unreadable key",
                """[{"a b":1,"z":[true,null,2.5]}]""",
                "[{:a b 1, :z [true nil 2.5]}]",
            ),
            Triple("a float", "1.5", "1.5"),
            Triple("a negative integer", "-3", "-3"),
            Triple("an integer beyond Long", "99999999999999999999", "99999999999999999999"),
            Triple("the number zero, which Clojure reads as truthy", "0", "0"),
            Triple("the empty string, which Clojure reads as truthy", "\"\"", "\"\""),
            // A string carrying every character `renderString` escapes. The JSON source and the
            // `pr-str` rendering coincide here, which is not a coincidence worth relying on but is
            // worth noting so a reader does not read the identical literals as a copy-paste slip:
            // JSON and Clojure spell `"`, `\` and a tab the same way. Measured retained value.
            Triple(
                "a string carrying quotes, a backslash and a tab",
                "\"with \\\"quotes\\\" and \\\\ backslash and \\ttab\"",
                "\"with \\\"quotes\\\" and \\\\ backslash and \\ttab\"",
            ),
            // Non-ASCII is emitted AS IS rather than escaped, on both sides -- a BMP character and an
            // astral one, the second being a surrogate pair. Sent as ASCII `\u` escapes so the request
            // bytes are unambiguous; expected as the characters themselves.
            Triple(
                "a string carrying non-ASCII and an astral character",
                "\"unicode: h\\u00e9llo \\ud83d\\ude00\"",
                "\"unicode: h\u00E9llo \uD83D\uDE00\"",
            ),
        )

        cases.forEach { (label, json, rendered) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, json)

            assertEquals(STATUS_BAD_REQUEST, response.status, "$label must be a 400.")
            val body = jsonObject(response)
            assertEquals(
                listOf(WIRE_KEY_SPECIFIC_ERRORS, WIRE_KEY_ERRORS),
                body.keys.toList(),
                "$label: the two frozen keys, in the frozen order, and no third key.",
            )
            assertEquals(
                listOf(MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + rendered),
                body[WIRE_KEY_SPECIFIC_ERRORS],
                "$label: at the root the humanized projection is a top-level ARRAY of message " +
                    "strings, not a map keyed by `orderings` — asserted by equality, so a map here " +
                    "fails on the JSON type as well as on the message.",
            )
            assertEquals(
                emptyMap<String, Any?>(),
                body[WIRE_KEY_ERRORS],
                "$label: `errors` is an EMPTY OBJECT at the root, because `invalid-params-errors` " +
                    "reduces over an empty failing path and never inserts a describe string.",
            )
        }

        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "Not one of these bodies bound, so none of them may have reached the repository.",
        )
        assertEquals(
            emptyList(),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "And no ordering row exists afterwards.",
        )
    }

    /**
     * JSON `null`, JSON `false` and a JSON object keep the missing-key envelope — the control for the
     * case above, and the trap in QA Issue 1.
     *
     * `false` looks like every other top-level scalar and behaves like `null`, because the retained arm
     * is `(or params {})` and **`false` is falsey in Clojure** — so a `false` body becomes `{}` and
     * answers `missing required key, received: nil`, byte-identical to `{}` itself. `0` and `""` are
     * truthy in Clojure and are root refusals; they are rows of
     * [aTopLevelNonObjectBodyIsRefusedAtTheRoot] for exactly that contrast. Both legs were measured on
     * all four.
     *
     * This is not a redundant control. A fix that treated every non-object body as a root refusal would
     * satisfy every row of the case above and break these three, and nothing in that case could tell:
     * `null` and `false` are the two inputs where the retained answer is decided by Clojure truthiness
     * rather than by JSON type, and the object row is what holds the by-path projection in place for
     * the whole endpoint.
     */
    @Test
    @DisplayName("failure: a null, false or object body keeps the missing-required-key envelope")
    fun aFalseyOrObjectBodyKeepsTheMissingRequiredKeyEnvelope() {
        val absent: String = MESSAGE_MISSING_REQUIRED_KEY + RECEIVED_CLAUSE + "nil"
        val cases: List<Pair<String, String>> = listOf(
            "a JSON null body" to "null",
            "a JSON false body, which Clojure reads as falsey" to "false",
            "an empty JSON object body" to "{}",
        )

        cases.forEach { (label, json) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, json)

            assertEquals(STATUS_BAD_REQUEST, response.status, "$label must be a 400.")
            val body = jsonObject(response)
            assertEquals(
                listOf(WIRE_KEY_SPECIFIC_ERRORS, WIRE_KEY_ERRORS),
                body.keys.toList(),
                "$label: the two frozen keys, in the frozen order.",
            )
            assertEquals(
                atOrderings(absent),
                objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
                "$label: `(or params {})` substitutes an empty map, so the schema reports an ABSENT " +
                    "`orderings` key — a map keyed by `orderings`, never the root-level array.",
            )
            assertEquals(
                mapOf("orderings" to DESCRIBE_ORDERINGS),
                objectAt(body, WIRE_KEY_ERRORS),
                "$label: and `errors` carries the `orderings` describe string, not an empty object.",
            )
        }

        assertEquals(0, journal.countOf(EVENT_REPLACE_ORDERING), "No falsey or object body may write.")
    }

    /** `specific-errors` shaped for a failure on the `orderings` container itself. */
    private fun atOrderings(message: String): Map<String, Any?> =
        mapOf("orderings" to listOf(message))

    /**
     * `specific-errors` shaped for a failure on a MEMBER of element 0 — the projection keeps the
     * index, so the leaf sits inside a per-element map.
     */
    private fun atElementMember(member: String, message: String): Map<String, Any?> =
        mapOf("orderings" to listOf(mapOf(member to listOf(message))))

    /**
     * `specific-errors` shaped for a failure on element 0 ITSELF — one array level deeper than the
     * container's own failure, and with no member name, because none was reached.
     */
    private fun atElement(message: String): Map<String, Any?> =
        mapOf("orderings" to listOf(listOf(message)))

    /**
     * The element cascade is declared exactly once, and on the container's TYPE ARGUMENT — QA Issue 7.
     *
     * The behavioural cases around this one prove the cascade *fires*; they cannot distinguish which
     * declaration made it fire, so they passed while `web/dto/ReorderRequest` carried both a
     * container-level `@field:Valid` and a type-use `List<@Valid …>`. Hibernate Validator 9.1.0.Final
     * reports the container form as deprecated whenever it builds the class's constraint metadata:
     * `HV000271: Using @Valid on a container (java.util.List) is deprecated. You should apply the
     * annotation on the type argument(s). Affected element: orderings`. It is emitted on every engine
     * — H2 included — and it is the finding this case closes.
     *
     * ## Why this is a reflection assertion and not a log assertion
     *
     * The defect is a declaration, and the warning is only its symptom. Asserting on the absence of a
     * log line would pass for the wrong reason the moment logging configuration changed, and the fix
     * would then look done while the deprecated declaration was still there. So this reads exactly
     * what the validator reads — the field's runtime annotations, and the annotations on its annotated
     * type argument — and asserts the shape rather than the message.
     *
     * ## What it is really guarding
     *
     * `-Xemit-jvm-type-annotations`, set for this module in `backend/bookmarks/build.gradle.kts`.
     * Kotlin emits `RuntimeVisibleTypeAnnotations` only under that argument, so without it the type
     * argument carries nothing at runtime, this case fails, and the failure names the argument rather
     * than leaving a maintainer to discover that element validation had silently stopped cascading.
     * Measured after the change with `javap -v`: `RuntimeVisibleAnnotations` carries `NotNull` alone
     * and `RuntimeVisibleTypeAnnotations` carries `0: FIELD, location=[TYPE_ARGUMENT(0)]
     * jakarta.validation.Valid`.
     *
     * [NotNull] is asserted present in the same breath, because it is not interchangeable with the
     * cascade: a cascade over a `null` container traverses nothing, so removing it would make an
     * absent `orderings` key validate.
     */
    @Test
    @DisplayName("cascade: @Valid is declared once, on the type argument, and not on the field itself")
    fun theElementCascadeIsDeclaredOnlyOnTheContainersTypeArgument() {
        val field = ReorderRequest::class.java.getDeclaredField(ReorderRequest::orderings.name)

        assertNull(
            field.getAnnotation(Valid::class.java),
            "`ReorderRequest.orderings` must not carry a container-level @Valid. Hibernate Validator " +
                "still cascades from it, but reports HV000271 on every run and the pair of " +
                "declarations is a second chance for the `specific-errors` map to carry a doubled " +
                "entry. The type-argument declaration below is the one that must do the work.",
        )
        assertNotNull(
            field.getAnnotation(NotNull::class.java),
            "@field:NotNull must stay: a cascade over a null container traverses nothing, so without " +
                "it a body omitting `orderings` — or sending it as null — would validate.",
        )

        val annotatedType = field.annotatedType
        val parameterized = annotatedType as? AnnotatedParameterizedType
            ?: fail(
                "The field's annotated type must be parameterized for a type-argument annotation to " +
                    "exist at all; it was ${annotatedType.javaClass.name}.",
            )
        val typeArguments = parameterized.annotatedActualTypeArguments
        assertEquals(
            1,
            typeArguments.size,
            "`List<…>` has exactly one type argument, and it is the one the cascade must annotate.",
        )
        assertEquals(
            BookmarkOrderingDto::class.java,
            typeArguments[0].type,
            "The annotated type argument must be the element DTO, or this case would be asserting the " +
                "cascade onto something other than the elements being validated.",
        )
        assertNotNull(
            typeArguments[0].getAnnotation(Valid::class.java),
            "The element cascade must be visible on the type argument at RUNTIME. It is absent, which " +
                "means `-Xemit-jvm-type-annotations` is no longer being passed to this module's Kotlin " +
                "compilation (`backend/bookmarks/build.gradle.kts`): Kotlin emits " +
                "`RuntimeVisibleTypeAnnotations` only under that argument, and without them nothing " +
                "cascades into the elements at all.",
        )
    }

    @Test
    @DisplayName("failure: an invalid ordering element is reported at its indexed path, through the @Valid cascade")
    fun anInvalidOrderingElementIsReportedAtItsIndexedPath() {
        val response = dispatch(
            METHOD_PUT,
            ORDERING_PATH,
            "{\"orderings\":[{\"type\":\"bogus\",\"item_id\":0}]}",
        )

        assertEquals(STATUS_BAD_REQUEST, response.status)
        val body = jsonObject(response)
        assertEquals(
            mapOf(
                "orderings" to mapOf(
                    "type" to DESCRIBE_MODELS_ENUM,
                    "item_id" to DESCRIBE_POSITIVE_INT,
                ),
            ),
            objectAt(body, WIRE_KEY_ERRORS),
            "The `errors` projection drops list indices, so an element's failures collapse onto the " +
                "member path.",
        )
        assertEquals(
            mapOf(
                "orderings" to listOf(
                    mapOf(
                        "type" to listOf(MESSAGE_MODELS_ENUM + RECEIVED_CLAUSE + "\"bogus\""),
                        "item_id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "0"),
                    ),
                ),
            ),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "The `specific-errors` projection PRESERVES the index, so the cascade onto element 0 is " +
                "visible -- which is the whole observable effect of the @Valid cascade onto each element.",
        )
        assertEquals(0, journal.countOf(EVENT_REPLACE_ORDERING))
    }

    /**
     * A fractional `item_id` is REJECTED, not truncated and written.
     *
     * The retained schema is `ms/PositiveInt`, which is `[:int {:min 1}]`
     * (`src/metabase/util/malli/schema.clj:138-146`) applied to each element of `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:19-23`), so `1.5` is the wrong TYPE and the retained endpoint
     * answers 400. Jackson's `ACCEPT_FLOAT_AS_INT` is enabled by default and would truncate it to `1`
     * during binding, at which point `@Positive` sees a positive `Long` and passes it: the request would
     * answer 204 and write an ordering row for an item the caller never named, with no error anywhere.
     * `config/JacksonConfig.kt` disables that feature, which is what this asserts -- through the
     * production dispatch route, since the coercion happens inside the message converter and nothing
     * above it can see that it happened.
     *
     * Both halves are asserted: the status and body the caller receives, and that no row was written.
     * The second is the one that distinguishes a rejection from a silent success, and it is why the
     * repository call count and the fake database are both checked.
     */
    @Test
    @DisplayName("failure: a fractional item_id is 400 and writes nothing, rather than being truncated")
    fun aFractionalItemIdIsRejectedRatherThanTruncated() {
        val response = dispatch(
            METHOD_PUT,
            ORDERING_PATH,
            "{\"orderings\":[{\"type\":\"card\",\"item_id\":1.5}]}",
        )

        assertEquals(STATUS_BAD_REQUEST, response.status, "A fractional id is not an integer, so this is a 400.")
        val body = jsonObject(response)
        assertEquals(
            mapOf("orderings" to mapOf("item_id" to DESCRIBE_POSITIVE_INT)),
            objectAt(body, WIRE_KEY_ERRORS),
            "The failure is attributed to `item_id`, at the same path the constraint-driven case uses.",
        )
        assertEquals(
            mapOf(
                "orderings" to listOf(
                    mapOf("item_id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "1.5")),
                ),
            ),
            objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
            "The rejected value is reported, unquoted and as sent. The body travels the unreadable-body " +
                "translation, which reads the value out of the submitted document at the path Jackson " +
                "attributed the failure to, so the humanized clause reads the same `1.5` a Clojure " +
                "`Double` would print in the retained body.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "The request must not reach the ordering repository at all: a truncated `1` would have been " +
                "written as a legitimate-looking row.",
        )
        assertEquals(
            emptyList(),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "And nothing was persisted, which is the difference between a rejection and a silent success.",
        )
    }

    /**
     * The same rejection for a fractional value in a LATER element, and an integral list still succeeds.
     *
     * Two regressions in one test, deliberately: a rejection that only covered the first element would
     * pass the test above while leaving the defect reachable, and a mapper setting that rejected
     * fractional numbers by rejecting integral ones too would also pass it. The second dispatch is
     * therefore the control, and it must reach the repository with both entries in order.
     */
    @Test
    @DisplayName("failure: a fractional item_id in a later element is 400 too, and an integral list still succeeds")
    fun aFractionalItemIdInALaterElementIsRejectedAndAnIntegralListStillSucceeds() {
        val rejected = dispatch(
            METHOD_PUT,
            ORDERING_PATH,
            "{\"orderings\":[{\"type\":\"card\",\"item_id\":$CARD_ID},{\"type\":\"card\",\"item_id\":12.5}]}",
        )

        assertEquals(STATUS_BAD_REQUEST, rejected.status, "The element's position does not change the answer.")
        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "One unbindable element rejects the whole body, exactly as one invalid element does: the " +
                "retained schema validates the sequence as a whole.",
        )
        assertEquals(emptyList(), db.orderingOf(ACTING_USER_ID.toLong()), "Nothing was written.")

        val accepted = putOrdering("card" to CARD_ID, "dashboard" to DASHBOARD_ID)

        assertEquals(STATUS_NO_CONTENT, accepted.status, "An integral list is unaffected by the setting.")
        assertEquals(
            ACTING_USER_ID.toLong() to listOf(
                BookmarkOrderingEntry("card", CARD_ID),
                BookmarkOrderingEntry("dashboard", DASHBOARD_ID),
            ),
            orderingRepository.calls.last(),
            "Both entries reach the repository, in the order the caller sent them.",
        )
    }

    // =====================================================================================
    // `item_id`: the retained `[:int]` DECODER, and the value the humanizer prints
    //
    // The two tests above prove that a FRACTIONAL id is refused rather than truncated, which is what
    // disabling `ACCEPT_FLOAT_AS_INT` buys. That setting is too coarse on its own: it refuses every
    // floating-point token, and the retained pipeline ACCEPTS the integral ones. `[:int]`'s decoder
    // runs before its validator -- `mt/json-transformer`'s `-number->long`
    // (`malli/transform.cljc:99-103`), composed at `src/metabase/api/macros.clj:305-319` -- and
    // rewrites any number equal to its own `Math/round` into that `Long`. So `1e3` is stored as
    // `1000`, `1.0` as `1`, and `-1e3` is refused by `:min 1` while REPORTING the decoded `-1000`.
    // Measured on a running retained instance, all twelve rows below (QA P5-1).
    //
    // `web/dto/BookmarkOrderingDto.kt`'s `RetainedItemIdDeserializer` is the acceptance half and
    // `web/BookmarkExceptionHandler.kt`'s `reportedValueOf` the rendering half; both delegate to the
    // one decode function, so they cannot disagree about what an integer is. Both halves are asserted
    // here through production dispatch, because the decode happens inside the message converter and
    // the rendering inside the exception resolver -- neither is observable from above.
    //
    // What is NOT asserted here: the byte sequence a client's `1e3` actually arrives as. The host
    // parses the body before the route map and compat re-encodes the parsed value
    // (`src/metabase/server/middleware/json.clj`, `RingTypes.reEncodedBody`), so over the composed
    // stack the module is handed Cheshire's rendering -- `1000.0` for `1e3`, and the JSON STRING
    // `"Infinity"` for `1e400`. That seam belongs to the differential suite, which is the only leg
    // that can see both sides of it; the rows here fix the module's own behaviour for every form,
    // re-encoded or not, which is what makes the module correct wherever it is mounted.
    // =====================================================================================

    @TestFactory
    @DisplayName("item_id decode: an integral value in floating-point form is accepted and stored decoded")
    fun integralFloatingPointItemIdFormsAreAcceptedAndStoredDecoded(): List<DynamicTest> =
        listOf(
            // The bare integer, which never depended on the decoder -- the control row.
            "1000" to 1000L,
            // Exponent notation, in all three spellings JSON allows.
            "1e3" to 1000L,
            "1E3" to 1000L,
            "1e+3" to 1000L,
            // What Cheshire re-encodes every one of those three as, so the composed stack is covered too.
            "1000.0" to 1000L,
            // A trailing zero fraction, and an exponent that cancels a leading one.
            "1.0" to 1L,
            "0.0000001e7" to 1L,
            // Beyond `Double`'s precision: the tail is ALREADY lost by the time any decoder sees the
            // value, so the retained leg answers 204 and stores `1`. Reading the token as a
            // `BigDecimal` would see a fraction and answer 400 -- which is why it is read as a `Double`.
            "1.00000000000000001" to 1L,
        ).map { (literal, expected) ->
            DynamicTest.dynamicTest("item_id decode: $literal") {
                resetCollaborators()

                val response = dispatch(METHOD_PUT, ORDERING_PATH, orderingBodyWithRawItemId(literal))

                assertEquals(
                    STATUS_NO_CONTENT,
                    response.status,
                    "`item_id: $literal` is an integer to the retained decoder, so the request succeeds.",
                )
                assertEquals(
                    ACTING_USER_ID.toLong() to listOf(BookmarkOrderingEntry(BookmarkTargets.wireNameOf(TargetKind.CARD), expected)),
                    orderingRepository.calls.last(),
                    "The DECODED value is what is written: `$literal` must persist as $expected, not as " +
                        "the `Double` the parser produced and not as a truncation of it.",
                )
            }
        }

    @TestFactory
    @DisplayName("item_id decode: a value the decoder leaves alone is 400, reporting exactly what retained reports")
    fun itemIdFormsTheDecoderLeavesAloneAreRejectedWithTheRetainedRendering(): List<DynamicTest> =
        listOf(
            // A fraction: not equal to its own round, so the decoder leaves it and `:int` refuses it.
            "1.5" to "1.5",
            // Outside `Long`: `Math/round` saturates to `Long/MAX_VALUE`, whose `double` is
            // `9.223372036854776E18` rather than `1.0E19`, so the equality fails and the value stays a
            // float -- printed as `pr-str` prints the `Double`, exponent and all.
            "1e19" to "1.0E19",
            // Non-finite: not integral either, and Clojure spells all three its own way. A client
            // cannot reach this over the composed stack (see the note above), but a module must not
            // print `Infinity` where the retained humanizer prints `##Inf`.
            "1e400" to "##Inf",
            "-1e400" to "##-Inf",
            // DECODED, then refused by `:min 1` -- the two rows that were printing `-1000.0` and `0.0`.
            "-1e3" to "-1000",
            "0e0" to "0",
            // A float so small it decodes to zero, which `:min 1` then refuses.
            "1e-400" to "0",
            // The string arm of the same composed transformer: `-string->long` parses these two, so the
            // report is BARE, and leaves the rest, so the report keeps its quotes.
            "\"-5\"" to "-5",
            "\"0\"" to "0",
            "\"abc\"" to "\"abc\"",
            "\"1.5\"" to "\"1.5\"",
            // Integral but beyond `Long`: `(integer? x)` returns it unchanged and it prints bare, with
            // no `N` suffix, because the decoder produces a `java.math.BigInteger`.
            "99999999999999999999" to "99999999999999999999",
        ).map { (literal, received) ->
            DynamicTest.dynamicTest("item_id reject: $literal") {
                resetCollaborators()

                val response = dispatch(METHOD_PUT, ORDERING_PATH, orderingBodyWithRawItemId(literal))

                assertEquals(
                    STATUS_BAD_REQUEST,
                    response.status,
                    "`item_id: $literal` is not an integer greater than zero once decoded, so this is a 400.",
                )
                val body = jsonObject(response)
                assertEquals(
                    mapOf("orderings" to mapOf("item_id" to DESCRIBE_POSITIVE_INT)),
                    objectAt(body, WIRE_KEY_ERRORS),
                    "The `errors` projection is the schema's `describe`, whatever the value was.",
                )
                assertEquals(
                    mapOf(
                        "orderings" to listOf(
                            mapOf(
                                "item_id" to listOf(
                                    DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + received,
                                ),
                            ),
                        ),
                    ),
                    objectAt(body, WIRE_KEY_SPECIFIC_ERRORS),
                    "The `, received: ` clause must read `$received`: the humanized value follows the " +
                        "retained DECODER, not the submitted token.",
                )
                assertEquals(
                    0,
                    journal.countOf(EVENT_REPLACE_ORDERING),
                    "A rejected body reaches no repository, so nothing is written for `$literal`.",
                )
                assertEquals(
                    emptyList(),
                    db.orderingOf(ACTING_USER_ID.toLong()),
                    "And nothing was persisted, which is what separates a rejection from a quiet success.",
                )
            }
        }

    /**
     * The decode function itself, at the two boundaries no request body can express.
     *
     * Everything above goes through dispatch, which is the right instrument for a wire contract but
     * cannot reach the saturation boundary of `Math/round`: the values on either side of it are
     * `9.223372036854776E18` and `1.0E19`, and the first of them is accepted, written, and then
     * refused by a 32-bit column -- a database answer that would say nothing about the decoder. So
     * the boundary is asserted on the function, and the wire rows above assert the values a client
     * can actually observe.
     *
     * `9.223372036854776E18` is exactly `Long.MAX_VALUE` as a `Double`, so `Math/round` returns
     * `Long/MAX_VALUE` and the equality HOLDS: the retained decoder coerces it, and so must this one.
     * One step further out, `1.0E19` rounds to the same `Long/MAX_VALUE` whose `double` is no longer
     * equal, so the value stays a float -- which is why the retained leg reports `received: 1.0E19`
     * rather than a coerced integer.
     */
    @Test
    @DisplayName("item_id decode: the Math.round saturation boundary is coerced on one side and left alone on the other")
    fun theItemIdDecoderMatchesRetainedAtTheSaturationBoundary() {
        assertEquals(
            Long.MAX_VALUE,
            BookmarkOrderingDto.decodedItemId(9.223372036854776E18),
            "`Long/MAX_VALUE` as a `Double` is equal to its own round, so the retained decoder coerces it.",
        )
        assertNull(
            BookmarkOrderingDto.decodedItemId(1.0E19),
            "One step beyond, the saturated round is no longer equal, so the value stays a float.",
        )
        assertEquals(
            0L,
            BookmarkOrderingDto.decodedItemId(-0.0),
            "Negative zero rounds to zero and is equal to it, so it decodes -- and `:min 1` then refuses it.",
        )
        assertNull(
            BookmarkOrderingDto.decodedItemId(Double.NaN),
            "`Math/round` of NaN is 0, which is NOT equal to NaN; the explicit finiteness test says so.",
        )
        assertNull(
            BookmarkOrderingDto.decodedItemId(Double.POSITIVE_INFINITY),
            "An infinity is not integral, however `Math/round` saturates it.",
        )
        assertEquals(
            -5L,
            BookmarkOrderingDto.decodedItemId("-5"),
            "The string arm is `Long/parseLong`, which accepts a leading sign.",
        )
        assertNull(
            BookmarkOrderingDto.decodedItemId("1.5"),
            "`Long/parseLong` refuses a fraction, and the retained decoder then leaves the STRING in " +
                "place -- which is why the humanized clause keeps its quotes.",
        )
        assertNull(
            BookmarkOrderingDto.decodedItemId(" 12"),
            "And refuses surrounding whitespace, matching `Long/parseLong` exactly.",
        )
    }

    // =====================================================================================
    // JSON nesting depth: the module's parser must not be stricter than the host's
    //
    // The host parses every JSON body before the route map, with Jackson 2.21.5 through Cheshire
    // (`src/metabase/server/middleware/json.clj:93-103`), whose maximum nesting depth is 1000.
    // Jackson 3.1.4 defaults to 500, so a body the host accepted and handed on was refused by this
    // module -- and refused with a body that reported `missing required key, received: nil` for a key
    // that was present, because the same limit also defeated the diagnostic re-read the exception
    // handler performs (QA P5-2). `config/JacksonConfig.kt`'s factory customizer raises the limit to
    // the host's; these cases measure both reads at once, since the misleading message can only be
    // produced by the re-read and the 204 can only be produced by the bind.
    //
    // Depth here counts nested arrays under an IGNORED member, which is what makes the case a depth
    // case and not a schema case: `orderings` itself stays valid, so the only thing that can refuse
    // the request is the parser.
    // =====================================================================================

    @TestFactory
    @DisplayName("nesting depth: a body nested as deeply as the host allows is accepted, not refused")
    fun bodiesNestedAsDeeplyAsTheHostAllowsAreAccepted(): List<DynamicTest> =
        listOf(
            // Below Jackson 3's old default, so this row passed before the fix -- the control that
            // shows the depths are being counted the same way on both sides of it.
            499,
            // Exactly Jackson 3's old default: the first depth the module used to refuse.
            500,
            // The deepest body the host can hand on: 1000 is refused by the host itself, so no
            // request can reach a handler deeper than this.
            999,
        ).map { depth ->
            DynamicTest.dynamicTest("nesting depth: $depth is accepted") {
                resetCollaborators()

                val response = dispatch(METHOD_PUT, ORDERING_PATH, deeplyNestedOrderingBody(depth, "[]"))

                assertEquals(
                    STATUS_NO_CONTENT,
                    response.status,
                    "A body nested $depth deep is within the host's own limit, so the module must accept " +
                        "it: the retained endpoint answers 204 for exactly this body.",
                )
            }
        }

    @Test
    @DisplayName("nesting depth: a deep body with an invalid entry is the ordinary 400, never a 500")
    fun aDeepBodyWithAnInvalidEntryStillProducesTheOrdinaryValidationBody() {
        val response = dispatch(
            METHOD_PUT,
            ORDERING_PATH,
            deeplyNestedOrderingBody(999, "[{\"type\":\"card\",\"item_id\":1.5}]"),
        )

        assertEquals(
            STATUS_BAD_REQUEST,
            response.status,
            "The depth is legal and the entry is not, so this is the ordinary validation 400.",
        )
        assertEquals(
            mapOf(
                "orderings" to listOf(
                    mapOf("item_id" to listOf(DESCRIBE_POSITIVE_INT + RECEIVED_CLAUSE + "1.5")),
                ),
            ),
            objectAt(jsonObject(response), WIRE_KEY_SPECIFIC_ERRORS),
            "The diagnostic re-read must reach the value at this depth as well. `submittedBodyOf` is " +
                "documented never to fail -- a re-read that hit a limit the BIND did not would report " +
                "every value as `nil`, turning an accurate 400 into a misleading one, and a re-read " +
                "that threw would turn it into a 500.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "And an invalid entry writes nothing, however deep the body around it is.",
        )
    }

    @Test
    @DisplayName("nesting depth: a body deeper than the host allows is refused rather than parsed")
    fun aBodyDeeperThanTheHostAllowsIsRefused() {
        // 1000 nested arrays inside the outer object is 1001 levels, which is one past the limit --
        // the same arithmetic on both sides, which is the point: the module's ceiling is the host's,
        // not higher. In production this request never reaches the module at all; the host refuses it
        // while parsing and answers before the route map, so what is asserted here is only that the
        // module did not raise its own ceiling above the host's.
        val response = dispatch(METHOD_PUT, ORDERING_PATH, deeplyNestedOrderingBody(1000, "[]"))

        assertEquals(
            STATUS_BAD_REQUEST,
            response.status,
            "One level past the host's limit is refused by the module's parser, and a body the parser " +
                "cannot read is an unreadable body -- the 400 path, not an unhandled failure.",
        )
        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "Nothing is written for a body that was never read.",
        )
    }

    // =====================================================================================
    // Content negotiation -- the request's `Accept` header decides nothing
    //
    // The retained stack never reads it. `wrap-streamed-json-response*` serializes any collection
    // body and labels it JSON without consulting it (`src/metabase/server/middleware/json.clj:56-68`),
    // and `add-content-type*` labels an unlabelled body (`.../misc.clj:36-41`). Boot's default
    // negotiation manager DID read it, so a client sending `Accept: text/plain` or
    // `Accept: application/xml` was answered 406 by `AbstractMessageConverterMethodProcessor` -- and
    // on `POST` that 406 was raised on the way OUT, after the row had been inserted and committed,
    // so the caller was told a successful create had failed.
    // `config/WebConfig.configureContentNegotiation` closes it; these cases measure it at module
    // level, and the differential suite measures it against the retained leg.
    // =====================================================================================

    @Test
    @DisplayName("negotiation: GET answers 200 JSON under every Accept value, including ones no converter writes")
    fun getIgnoresTheAcceptHeader() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        HOSTILE_ACCEPT_VALUES.forEach { accept ->
            val response = dispatch(METHOD_GET, LIST_PATH, accept = accept)

            assertEquals(STATUS_OK, response.status, "`Accept: $accept` must not change the status.")
            assertEquals(
                listOf(HostServletResponse.JSON_CONTENT_TYPE),
                contentTypeOf(response),
                "`Accept: $accept` must not change the response media type: the retained stack labels the " +
                    "body from what it IS, never from what was asked for.",
            )
            assertEquals(
                listOf(BookmarkTargets.wireNameOf(TargetKind.CARD)),
                typesOf(response),
                "`Accept: $accept` must not change the body.",
            )
            assertNoNegotiationHeader(response, "GET under `Accept: $accept`")
        }
    }

    @Test
    @DisplayName("negotiation: POST answers 200 with the raw row under every Accept value, and commits once")
    fun postIgnoresTheAcceptHeaderAndStillCommitsExactlyOneRow() {
        // One target per `Accept` value, so each create is a first create rather than a duplicate, and
        // the committed rows can be counted at the end without a delete in between muddying the count.
        val targets = listOf(TargetKind.CARD, TargetKind.DASHBOARD, TargetKind.COLLECTION, TargetKind.DOCUMENT)
        assertEquals(
            HOSTILE_ACCEPT_VALUES.size,
            targets.size,
            "Each `Accept` value needs its own target, or a later create becomes a duplicate and this " +
                "case stops measuring negotiation.",
        )

        HOSTILE_ACCEPT_VALUES.zip(targets).forEach { (accept, target) ->
            val itemId = seedItem(target)

            val response = dispatch(METHOD_POST, itemPathOf(target, itemId), accept = accept)

            assertEquals(
                STATUS_OK,
                response.status,
                "`Accept: $accept` on POST must answer 200. A 406 here is raised AFTER the insert has " +
                    "committed, so the caller is told a successful create failed.",
            )
            assertEquals(
                listOf(HostServletResponse.JSON_CONTENT_TYPE),
                contentTypeOf(response),
                "The create response's media type is fixed, not negotiated.",
            )
            assertEquals(
                setOf(WIRE_KEY_ID, WIRE_KEY_USER_ID, itemIdColumnOf(target), WIRE_KEY_CREATED_AT),
                jsonObject(response).keys,
                "`Accept: $accept` must not change the raw inserted row's key set.",
            )
            assertNoNegotiationHeader(response, "POST under `Accept: $accept`")
        }

        assertEquals(
            targets.map { target -> target to itemIdOf(target) },
            db.bookmarkRows.map { row -> row.target to row.itemId },
            "Exactly one row per create, and no row from a create that was reported as failing: the " +
                "state a hostile `Accept` leaves behind is the state a plain one leaves behind.",
        )
    }

    @Test
    @DisplayName("negotiation: both 204 operations answer 204 with no header under every Accept value")
    fun theTwoNoContentOperationsIgnoreTheAcceptHeader() {
        seedCard()

        HOSTILE_ACCEPT_VALUES.forEach { accept ->
            val deleted = dispatch(METHOD_DELETE, itemPathOf(TargetKind.CARD, CARD_ID), accept = accept)
            val reordered = dispatch(
                METHOD_PUT,
                ORDERING_PATH,
                orderingsBody(BookmarkTargets.wireNameOf(TargetKind.CARD) to CARD_ID),
                accept = accept,
            )

            assertEquals(STATUS_NO_CONTENT, deleted.status, "`Accept: $accept` must not change the delete 204.")
            assertEquals(STATUS_NO_CONTENT, reordered.status, "Nor the reorder 204.")
            // Held to the empty MAP rather than to "no Content-Type": a `ResponseEntity<Void>` selects no
            // converter, so negotiation cannot reach this path at all, and any header appearing here would
            // be one the framework added on the way out.
            assertEquals(emptyMap(), deleted.headers, "The delete 204 carries no header under `Accept: $accept`.")
            assertEquals(emptyMap(), reordered.headers, "Nor does the reorder 204.")
        }
    }

    @Test
    @DisplayName("negotiation: the plain-text and JSON error bodies keep their own media type under a hostile Accept")
    fun errorBodiesKeepTheirExplicitMediaTypeUnderAHostileAccept() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        // Three error paths, one per media-type decision this module makes: an explicit `text/plain`
        // body, an explicit `application/json` body, and the 404 whose body the service raises.
        val duplicate = dispatch(METHOD_POST, itemPathOf(TargetKind.CARD, CARD_ID), accept = "text/plain")
        facade.scriptedRead = AccessResult.NotFound
        val notFound = dispatch(METHOD_POST, itemPathOf(TargetKind.DASHBOARD, DASHBOARD_ID), accept = "application/xml")
        facade.scriptedRead = AccessResult.Allowed
        val invalid = dispatch(METHOD_PUT, ORDERING_PATH, "{}", accept = "application/xml")

        assertEquals(STATUS_BAD_REQUEST, duplicate.status, "The duplicate create is still a 400.")
        assertEquals(listOf("text/plain"), contentTypeOf(duplicate), "Set explicitly, so unnegotiated.")
        assertEquals(BODY_DUPLICATE, bodyText(duplicate), "And still unquoted.")

        assertEquals(STATUS_NOT_FOUND, notFound.status, "The absent target is still a 404.")
        assertEquals(listOf("text/plain"), contentTypeOf(notFound), "Also explicit.")
        assertEquals(BODY_NOT_FOUND, bodyText(notFound))

        assertEquals(STATUS_BAD_REQUEST, invalid.status, "The rejected body is still a 400.")
        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            contentTypeOf(invalid),
            "The validation body names `application/json` itself, so `Accept: application/xml` cannot " +
                "turn it into a 406.",
        )
        assertEquals(setOf(WIRE_KEY_SPECIFIC_ERRORS, WIRE_KEY_ERRORS), jsonObject(invalid).keys)

        listOf(duplicate, notFound, invalid).forEach { response ->
            assertNoNegotiationHeader(response, "an error path under a hostile `Accept`")
        }
    }

    /**
     * Asserts that a response carries no `Accept` header of its own.
     *
     * Spring's `HttpMediaTypeNotAcceptableException` and `HttpMediaTypeNotSupportedException` handling
     * puts the supported types into an `Accept` RESPONSE header. The retained stack sets no such
     * header on any response, and AAP §0.10.2 compares responses against a named header allow-list, so
     * its presence is a parity failure in its own right — and, more usefully, it is the fingerprint of
     * a 406 or 415 that should no longer be reachable. Asserting its absence is therefore a check on
     * the mechanism rather than only on the status.
     */
    private fun assertNoNegotiationHeader(response: HostResponse, what: String) {
        val offending = response.headers.keys.filter { name ->
            name.equals(REQUEST_ACCEPT_HEADER, ignoreCase = true)
        }
        assertEquals(
            emptyList(),
            offending,
            "$what emitted an `Accept` response header, which only Spring's 406 and 415 paths add and " +
                "which the retained stack never sets. Headers: ${response.headers.keys}.",
        )
    }

    // =====================================================================================
    // Request media types -- the retained parse rule, reproduced at the seam
    //
    // `parse-json-or-exc` decodes the entity into `:body` only when the raw `content-type` matches
    // `^application/(.+?\+)?json` (`src/metabase/server/middleware/json.clj:93-103`). Otherwise the
    // request passes through undecoded, `request-body` discards the still-unparsed entity
    // (`src/metabase/api/macros.clj:607-612`), and `decode-and-validate-params` validates
    // `(or params {})` (`:405`) -- so a refused media type is answered by the SCHEMA, with the same
    // 400 an empty object gets, and never by a media-type error.
    //
    // Spring answered 415 instead, before the handler was entered and with an `Accept` response
    // header (QA F4-2). `servlet/HostServletRequest.effectiveContentType` closes it by presenting a
    // refused media type as `application/json` with a zero-length entity.
    // =====================================================================================

    @Test
    @DisplayName("media type: a refused request content type is answered exactly as an absent body is")
    fun aRefusedRequestContentTypeIsAnsweredAsAnAbsentBody() {
        // The reference answer, taken from the module rather than transcribed: `{}` is the value the
        // retained validator actually sees for a refused media type, so its response IS the contract
        // and every case below is held to it whole -- status, key set, `errors` and `specific-errors`.
        val reference = dispatch(METHOD_PUT, ORDERING_PATH, "{}")
        assertEquals(STATUS_BAD_REQUEST, reference.status, "The reference case must itself be the 400.")
        val referenceBody = jsonObject(reference)
        assertEquals(
            mapOf("orderings" to listOf(MESSAGE_MISSING_REQUIRED_KEY + RECEIVED_CLAUSE + "nil")),
            objectAt(referenceBody, WIRE_KEY_SPECIFIC_ERRORS),
            "The reference is only a reference if it is the measured retained body.",
        )

        val validBody = orderingsBody("card" to CARD_ID)
        val refused: List<Pair<String, String?>> =
            NON_JSON_REQUEST_CONTENT_TYPES.map { "a refused media type" to it } +
                listOf(
                    // A body with no media type at all: Spring read it as `application/octet-stream`
                    // and answered 415, while the retained regex has nothing to match and refuses.
                    "no media type at all" to null,
                    // The retained regex carries no case-insensitive flag and is applied to the raw
                    // header, so the retained leg does NOT decode this body either. Matching
                    // case-insensitively here would answer 204 where the retained leg answers 400.
                    "a casing variant of the JSON media type" to "Application/json",
                    // Refused for the same reason, and additionally the media type whose retained
                    // handling goes through `wrap-params` rather than `wrap-json-body`.
                    "a form-encoded media type" to "application/x-www-form-urlencoded",
                )

        refused.forEach { (label, contentType) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, validBody, contentType = contentType)

            assertEquals(
                STATUS_BAD_REQUEST,
                response.status,
                "$label ($contentType) must answer 400, not 415: the retained stack has no media-type " +
                    "refusal on this route at all -- it hands the schema an empty parameter map.",
            )
            assertEquals(
                referenceBody,
                jsonObject(response),
                "$label ($contentType) must produce the SAME body an absent `orderings` key produces, " +
                    "because that is literally what the retained endpoint sees.",
            )
            assertEquals(
                listOf(HostServletResponse.JSON_CONTENT_TYPE),
                contentTypeOf(response),
                "$label ($contentType): the refusal is a JSON validation body, not a plain-text one.",
            )
            assertNoNegotiationHeader(response, "$label ($contentType)")
        }

        assertEquals(
            0,
            journal.countOf(EVENT_REPLACE_ORDERING),
            "No refused request may reach the ordering repository: the body never bound, so there is " +
                "nothing to write, and a write here would mean a hostile media type had been parsed.",
        )
        assertEquals(
            emptyList(),
            db.orderingOf(ACTING_USER_ID.toLong()),
            "And no ordering row exists afterwards.",
        )
    }

    @Test
    @DisplayName("media type: every content type the retained regex admits still binds the body")
    fun anAdmittedRequestContentTypeStillBindsTheBody() {
        seedOrderingFixture()
        val validBody = orderingsBody("card" to CARD_ID)
        val admitted: List<Pair<String, String>> =
            JSON_REQUEST_CONTENT_TYPES.map { "an admitted media type" to it } +
                listOf(
                    // The retained regex is anchored only at its start, so this one is admitted and its
                    // body IS decoded. Spring's Jackson converter cannot read it, which is why
                    // `effectiveContentType` canonicalizes the token instead of passing it through: a
                    // verbatim hand-off would answer 415 for a body the retained leg accepts.
                    "an unanchored suffix the retained regex admits" to "application/jsonx",
                )

        admitted.forEachIndexed { index, (label, contentType) ->
            val response = dispatch(METHOD_PUT, ORDERING_PATH, validBody, contentType = contentType)

            assertEquals(
                STATUS_NO_CONTENT,
                response.status,
                "$label ($contentType) must still be accepted and answered 204.",
            )
            assertNull(response.body, "$label ($contentType): a 204 carries no body.")
            assertEquals(
                index + 1,
                journal.countOf(EVENT_REPLACE_ORDERING),
                "$label ($contentType) must reach the ordering repository -- one replacement per " +
                    "accepted request, so a silently dropped body shows up as a missing call.",
            )
            assertEquals(
                listOf(BookmarkOrderingEntry(BookmarkTargets.wireNameOf(TargetKind.CARD), CARD_ID)),
                db.orderingOf(ACTING_USER_ID.toLong()),
                "$label ($contentType): the decoded ordering is the one that was sent.",
            )
        }
    }

    @Test
    @DisplayName("media type: bodiless GET and DELETE are untouched by the parse rule")
    fun bodilessOperationsAreUntouchedByTheParseRule() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        // No `Content-Type` and no entity: nothing arrived to describe, so nothing is presented and
        // nothing changes. Asserted because the normalization deliberately leaves this case alone --
        // fabricating a media type for a request with no entity would be a claim about nothing.
        val listed = dispatch(METHOD_GET, LIST_PATH)
        val deleted = dispatch(METHOD_DELETE, itemPathOf(TargetKind.CARD, CARD_ID))

        assertEquals(STATUS_OK, listed.status, "A bodiless GET is unaffected.")
        assertEquals(
            listOf(BookmarkTargets.wireNameOf(TargetKind.CARD)),
            typesOf(listed),
            "And still answers with the caller's bookmarks.",
        )
        assertEquals(STATUS_NO_CONTENT, deleted.status, "A bodiless DELETE is unaffected.")
        assertEquals(emptyList(), db.bookmarkRows, "And still removes the row.")
    }

    /** The item id [seedItem] uses for a target, so a committed row can be identified by it. */
    private fun itemIdOf(target: TargetKind): Long = when (target) {
        TargetKind.CARD -> CARD_ID
        TargetKind.DASHBOARD -> DASHBOARD_ID
        TargetKind.COLLECTION -> COLLECTION_ID
        TargetKind.DOCUMENT -> DOCUMENT_ID
        TargetKind.EXPLORATION -> EXPLORATION_ID
    }

    @Test
    @DisplayName("failure: every JSON response carries exactly the frozen JSON content type")
    fun jsonResponsesCarryExactlyTheFrozenJsonContentType() {
        seedCard()

        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            contentTypeOf(postBookmark(TargetKind.CARD, CARD_ID)),
            "The create response's content type is the one literal the retained stack emits.",
        )
        assertEquals(
            listOf(HostServletResponse.JSON_CONTENT_TYPE),
            contentTypeOf(getBookmarks()),
            "So is the list response's.",
        )
        assertEquals(
            "application/json; charset=utf-8",
            HostServletResponse.JSON_CONTENT_TYPE,
            "The literal itself is frozen: the charset parameter's spelling, casing and position are part " +
                "of the wire contract, not a formatting choice.",
        )
    }

    @Test
    @DisplayName("failure: plain-text error bodies carry the bare text/plain content type and are unquoted")
    fun plainTextErrorBodiesCarryTheBareTextPlainContentTypeUnquoted() {
        seedCard()
        seedBookmark(TargetKind.CARD, CARD_ID)

        val response = postBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(
            listOf("text/plain"),
            contentTypeOf(response),
            "No charset parameter at all, exactly as `server/middleware/misc.clj:40` labels a string body.",
        )
        assertFalse(
            bodyText(response).startsWith("\""),
            "The body must be raw text: a String routed through the JSON converter would arrive wrapped " +
                "in quotes, which is why the plain-text converter is verified at context start.",
        )
        assertEquals(BODY_DUPLICATE, bodyText(response))
    }

    @Test
    @DisplayName("failure: a response with no body emits no Content-Type at all")
    fun emptyBodyResponsesEmitNoContentTypeAtAll() {
        seedCard()

        val deleted = deleteBookmark(TargetKind.CARD, CARD_ID)
        val reordered = putOrdering("card" to CARD_ID)

        assertNull(contentTypeOf(deleted), "There is nothing to label, so nothing is labelled.")
        assertNull(contentTypeOf(reordered), "Likewise for the reorder 204.")
        assertEquals(emptyMap(), deleted.headers, "The 204 carries no header of any kind.")
        assertEquals(emptyMap(), reordered.headers, "Nor does the reorder 204.")
    }

    @Test
    @DisplayName("failure: no response sets Content-Length or Transfer-Encoding")
    fun noResponseSetsContentLengthOrTransferEncoding() {
        seedCard()
        val responses = listOf(
            postBookmark(TargetKind.CARD, CARD_ID),
            getBookmarks(),
            deleteBookmark(TargetKind.CARD, CARD_ID),
            putOrdering("card" to CARD_ID),
            dispatch(METHOD_POST, "/bogus/$CARD_ID"),
        )

        responses.forEach { response ->
            val emitted = response.headers.keys.map { name -> name.lowercase(Locale.ROOT) }
            assertFalse(
                emitted.contains("content-length"),
                "Content-Length is the host's to set, not the module's; found $emitted.",
            )
            assertFalse(
                emitted.contains("transfer-encoding"),
                "Transfer-Encoding likewise; found $emitted.",
            )
        }
    }

    @Test
    @DisplayName("failure: GET with no bookmarks is 200 with an empty JSON array")
    fun getWithNoBookmarksIsTwoHundredWithAnEmptyJsonArray() {
        val response = getBookmarks()

        assertEquals(STATUS_OK, response.status)
        assertEquals(
            "[]",
            bodyText(response),
            "An empty list is an empty JSON array, never null and never an object.",
        )
        assertEquals(emptyList(), jsonArray(response))
    }

    @Test
    @DisplayName("failure: an unexpected failure escapes dispatch rather than becoming an error body")
    fun anUnexpectedFailureEscapesDispatchInsteadOfBecomingAnErrorBody() {
        facade.scriptedUserId = null

        val failure = assertFailsWith<Exception> { getBookmarks() }

        assertTrue(
            causeChainOf(failure).any { throwable -> throwable is IllegalStateException },
            "The controller advice registers no catch-all for Exception or Throwable, so an unexpected " +
                "failure escapes DispatcherServlet.service and reaches the host's own error handling " +
                "unchanged. Swallowing it here would have turned a retained 500 into a module-shaped body.",
        )
    }

    @Test
    @DisplayName("failure: a null-valued key is dropped from the list row, which is the other half of :29")
    fun getCardBookmarkOmitsDisplayKeyWhenTheCardHasNone() {
        seedCard(display = null)
        postBookmark(TargetKind.CARD, CARD_ID)

        val cardRow = rowOfType(getBookmarks(), "card")

        assertFalse(
            cardRow.containsKey(WIRE_KEY_DISPLAY),
            "Key presence is observable behaviour in both directions: `api_test.clj:29` asserts the key " +
                "IS there for a card with a display, and NON_NULL must drop it for a card without one, " +
                "reproducing the nil-dropping of `models/bookmark.clj:50`.",
        )
        assertFalse(cardRow.containsKey("description"), "The same holds for every optional member.")
        assertTrue(
            cardRow.keys.containsAll(setOf(WIRE_KEY_ID, WIRE_KEY_TYPE, WIRE_KEY_ITEM_ID, WIRE_KEY_NAME)),
            "The four always-present members stay present.",
        )
    }

    // =====================================================================================
    // The servlet adapters -- the module's highest-risk code
    //
    // They have no retained counterpart to diff against, and a partial HttpServletRequest fails in
    // ways Spring reports obscurely (AAP section 0.4.5), so their coverage is carried here.
    // =====================================================================================

    @TestFactory
    @DisplayName("adapter: all four methods travel the production dispatch route to their own status")
    fun allFourOperationsTravelTheProductionDispatchRoute(): List<DynamicTest> {
        val operations = listOf(
            Triple("GET /", METHOD_GET, STATUS_OK),
            Triple("POST /{model}/{id}", METHOD_POST, STATUS_OK),
            Triple("DELETE /{model}/{id}", METHOD_DELETE, STATUS_NO_CONTENT),
            Triple("PUT /ordering", METHOD_PUT, STATUS_NO_CONTENT),
        )
        return operations.map { (name, method, expected) ->
            DynamicTest.dynamicTest(name) {
                resetCollaborators()
                seedCard()
                val response = when (method) {
                    METHOD_GET -> getBookmarks()
                    METHOD_POST -> postBookmark(TargetKind.CARD, CARD_ID)
                    METHOD_DELETE -> deleteBookmark(TargetKind.CARD, CARD_ID)
                    else -> putOrdering("card" to CARD_ID)
                }
                assertEquals(expected, response.status, "$name must resolve and answer its own status.")
                assertTrue(
                    journal.events().isNotEmpty(),
                    "$name must reach a collaborator, which is what proves a handler ran rather than a " +
                        "framework default answering in its place.",
                )
            }
        }
    }

    @TestFactory
    @DisplayName("adapter: both path variables bind from the relative path, for every target")
    fun pathVariablesBindForEveryTargetFromTheRelativePath(): List<DynamicTest> =
        TargetKind.entries.map { target ->
            DynamicTest.dynamicTest("path variables: " + BookmarkTargets.wireNameOf(target)) {
                resetCollaborators()
                val itemId = seedItem(target)

                assertEquals(STATUS_OK, postBookmark(target, itemId).status)

                assertEquals(
                    listOf(target to itemId),
                    facade.readArguments,
                    "The per-request attribute map is what @PathVariable resolution reads; without it " +
                        "neither the model nor the id would bind and this would be a 500 rather than a 200.",
                )
            }
        }

    @Test
    @DisplayName("adapter: a query string does not disturb the request adapter")
    fun aQueryStringDoesNotDisturbTheRequestAdapter() {
        val response = dispatch(METHOD_GET, LIST_PATH, queryString = "ignored=1&other=two")

        assertEquals(
            STATUS_OK,
            response.status,
            "No /api/bookmark endpoint reads a query string, and the adapter must not break on one either.",
        )
        assertEquals(listOf(ACTING_USER_ID), unionQuery.userIds, "The list handler still ran.")
    }

    @Test
    @DisplayName("adapter: the reorder body is deserialized through the Kotlin constructor, in order")
    fun theReorderBodyIsDeserializedThroughTheKotlinConstructor() {
        val response = dispatch(
            METHOD_PUT,
            ORDERING_PATH,
            "{\"orderings\":[{\"type\":\"dashboard\",\"item_id\":12},{\"type\":\"card\",\"item_id\":11}]}",
        )

        assertEquals(STATUS_NO_CONTENT, response.status)
        assertEquals(
            listOf(
                ACTING_USER_ID.toLong() to listOf(
                    BookmarkOrderingEntry("dashboard", DASHBOARD_ID),
                    BookmarkOrderingEntry("card", CARD_ID),
                ),
            ),
            orderingRepository.calls,
            "A Kotlin data class binds through its primary constructor only when the Kotlin module is " +
                "registered, and the elements must arrive in wire order because the order IS the ordering.",
        )
    }

    @Test
    @DisplayName("adapter: an empty-body response carries a null body rather than an empty array")
    fun emptyBodyResponsesCarryANullBodyRatherThanAnEmptyArray() {
        seedCard()

        val deleted = deleteBookmark(TargetKind.CARD, CARD_ID)

        assertNull(
            deleted.body,
            "The response adapter emits null when nothing was written. Null versus an empty array is " +
                "itself the parity contract, because `api/generic-204-no-content` is {:status 204, :body nil}.",
        )
    }

    @TestFactory
    @DisplayName("adapter: every error status arrives on the HostResponse verbatim")
    fun everyErrorStatusArrivesOnTheHostResponseVerbatim(): List<DynamicTest> {
        val scenarios = listOf<Triple<String, () -> HostResponse, Int>>(
            Triple("validation 400", { dispatch(METHOD_POST, "/bogus/$CARD_ID") }, STATUS_BAD_REQUEST),
            Triple(
                "duplicate 400",
                {
                    seedCard()
                    seedBookmark(TargetKind.CARD, CARD_ID)
                    postBookmark(TargetKind.CARD, CARD_ID)
                },
                STATUS_BAD_REQUEST,
            ),
            Triple(
                "forbidden 403",
                {
                    seedCard()
                    facade.scriptedRead = AccessResult.Denied
                    postBookmark(TargetKind.CARD, CARD_ID)
                },
                STATUS_FORBIDDEN,
            ),
            Triple(
                "not found 404",
                {
                    seedCard()
                    facade.scriptedRead = AccessResult.NotFound
                    postBookmark(TargetKind.CARD, CARD_ID)
                },
                STATUS_NOT_FOUND,
            ),
        )
        return scenarios.map { (name, request, expected) ->
            DynamicTest.dynamicTest(name) {
                resetCollaborators()
                assertEquals(expected, request().status, "$name must reach the HostResponse unchanged.")
            }
        }
    }

    @Test
    @DisplayName("adapter: the request adapter refuses asynchronous dispatch outright")
    fun theRequestAdapterRefusesAsynchronousDispatch() {
        val request = adapterFor(METHOD_GET, LIST_PATH)

        assertFalse(
            request.isAsyncSupported,
            "No executor, async servlet or future may sit between the Ring handler and the controller: " +
                "the caller's thread carries the retained per-request bindings the facade reads, and a " +
                "hand-off would lose them silently rather than loudly.",
        )
        assertFailsWith<IllegalStateException>("startAsync() must refuse rather than return a context") {
            request.startAsync()
        }
        assertFailsWith<IllegalStateException>("the two-argument arity must refuse too") {
            request.startAsync(request, HostServletResponse())
        }
        assertFailsWith<IllegalStateException>("getAsyncContext() must refuse as well") {
            request.asyncContext
        }
    }

    @Test
    @DisplayName("adapter: the request reports an empty context path and servlet path")
    fun theRequestAdapterReportsAnEmptyContextPathAndServletPath() {
        val request = adapterFor(METHOD_POST, itemPathOf(TargetKind.CARD, CARD_ID))

        assertEquals(
            "",
            request.contextPath,
            "The module owns no context path: the host mounted the prefix, and claiming one here would " +
                "make every handler mapping miss.",
        )
        assertEquals("", request.servletPath, "Nor does it own a servlet path.")
    }

    @Test
    @DisplayName("adapter: the request carries the raw prefix-relative path as both URI and path info")
    fun theRequestAdapterCarriesTheRawPrefixRelativePath() {
        val request = adapterFor(METHOD_POST, "/card/42")

        assertEquals(
            "/card/42",
            request.pathInfo,
            "`-route-map-handler` rewrites :path-info to the remainder before invoking the handler " +
                "(`handlers.clj:18-25`), so this is already relative and must stay so.",
        )
        assertEquals("/card/42", request.requestURI, "The request URI is the same relative form.")
        assertEquals(METHOD_POST, request.method, "The method is carried through verbatim.")
    }

    @Test
    @DisplayName("adapter: the module binds no port, and its DispatcherServlet was nonetheless initialized")
    fun theModuleBindsNoPortAndItsServletWasInitialized() {
        assertEquals(-1, NoOpWebServerFactory.NO_PORT, "A module inside the host JVM binds no listener.")

        val webServerContext = moduleContext as WebServerApplicationContext
        val webServer = requireNotNull(webServerContext.webServer) {
            "The servlet web-server application context has no WebServer, so Boot's servlet-web " +
                "lifecycle never completed and no servlet was initialized."
        }
        assertEquals(
            NoOpWebServerFactory.NO_PORT,
            webServer.port,
            "Boot's servlet-web lifecycle completed against the no-op factory, so no real container was " +
                "auto-configured in its place.",
        )
        assertNotNull(
            dispatcherServlet.servletConfig,
            "The no-op web server's start() is the one site that calls Servlet.init, and without it the " +
                "servlet would answer the first request with no handler mappings, no message converters " +
                "and no exception resolvers.",
        )
        assertEquals(
            1,
            moduleContext.getBeansOfType(DispatcherServlet::class.java).size,
            "Exactly one DispatcherServlet, or which one serves a request would be undefined.",
        )
    }

    @Test
    @DisplayName("adapter: ModuleHandler.init is total and opens no connection")
    fun moduleInitIsTotalAndOpensNoConnection() {
        val module = BookmarksModule()
        val refusingDataSource = RefusingDataSource()
        val initJournal = CallJournal()

        module.init(HostServices(RecordingFacade(initJournal), refusingDataSource))
        try {
            assertEquals(
                0,
                refusingDataSource.connectionAttempts,
                "init must open no JDBC connection, execute no transaction and probe no schema: it is " +
                    "reached from an unconditional top-level definition on the retained side, evaluated " +
                    "during the release ahead-of-time sweep, where no database exists to connect to.",
            )
            assertEquals(
                emptyList(),
                initJournal.events(),
                "Nor may init consult the boundary facade; there is no request and so no principal.",
            )
            val servlet = requireNotNull(module.applicationContext) {
                "init must leave a started context behind."
            }.getBean(DispatcherServlet::class.java)
            assertNotNull(
                servlet.servletConfig,
                "init verifies the servlet was initialized and fails loudly otherwise, so a started " +
                    "module always has a usable servlet.",
            )
            assertNull(
                module.handle(hostRequestFor(METHOD_GET, "/nope")),
                "The production handle path declines a request outside the published operations, on the " +
                    "calling thread, with no collaborator involved -- so the host's routing continues to " +
                    "its own terminal 404 (`src/metabase/api_routes/routes.clj:150-153`).",
            )
            assertEquals(
                0,
                refusingDataSource.connectionAttempts,
                "And still no connection after a request the module declines.",
            )
        } finally {
            module.applicationContext?.close()
        }
    }

    /**
     * Ownership is answered before the runtime is consulted, and the before-init diagnostic survives.
     *
     * Two properties of one ordering, on a module that was never initialized -- which is why this test
     * starts no context and costs nothing:
     *
     *  - a request the module does not own is declined without touching the runtime, so an uninitialized
     *    module still answers the ownership question correctly rather than throwing for a request it was
     *    never going to serve;
     *  - a request it DOES own still throws the before-init diagnostic, so the ordering has not been
     *    turned into a silent decline that would make a mis-mounted module look like a routing gap.
     */
    @Test
    @DisplayName("adapter: ownership is decided before the runtime, and the before-init diagnostic survives")
    fun ownershipIsDecidedBeforeTheRuntimeAndTheBeforeInitDiagnosticSurvives() {
        val uninitialized = BookmarksModule()

        assertNull(
            uninitialized.handle(hostRequestFor(METHOD_GET, "/nope")),
            "A request outside the published operations is declined without consulting the Spring " +
                "context, so the ownership answer does not depend on having started.",
        )
        val failure = assertFailsWith<IllegalStateException> {
            uninitialized.handle(hostRequestFor(METHOD_GET, LIST_PATH))
        }
        assertTrue(
            failure.message.orEmpty().contains("ModuleHandler.init"),
            "A request the module OWNS must still fail loudly before init, naming the contract it " +
                "violates; the message was \"${failure.message}\". Declining it instead would present a " +
                "mis-mounted module as a routing gap.",
        )
    }

    @Test
    @DisplayName("adapter: the host DataSource is never asked for a connection by any request")
    fun theHostDataSourceIsNeverAskedForAConnection() {
        seedCard()

        postBookmark(TargetKind.CARD, CARD_ID)
        getBookmarks()
        putOrdering("card" to CARD_ID)
        deleteBookmark(TargetKind.CARD, CARD_ID)

        assertEquals(
            0,
            hostDataSource.connectionAttempts,
            "The persistence configuration connects lazily over the host DataSource and the stand-ins " +
                "issue no statement, so this task needs no driver at all -- which is what makes it the " +
                "fast, hermetic half of the two-task split. An assertion that genuinely needs a database " +
                "belongs in backend/module-verification.",
        )
    }

    // -------------------------------------------------------------------------------------
    // Helpers used only by the adapter assertions
    // -------------------------------------------------------------------------------------

    /** A [HostRequest] with no body and no query string, for the adapter's own assertions. */
    private fun hostRequestFor(method: String, pathInfo: String): HostRequest =
        HostRequest(method, pathInfo, null, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    /** The production request adapter over [hostRequestFor], for assertions about the adapter itself. */
    private fun adapterFor(method: String, pathInfo: String): HostServletRequest =
        HostServletRequest(hostRequestFor(method, pathInfo), moduleServletContext)

    /** A throwable and every cause beneath it, bounded so a self-referential chain cannot loop. */
    private fun causeChainOf(throwable: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = throwable
        while (current != null && chain.size < MAX_CAUSE_DEPTH) {
            chain += current
            current = current.cause.takeIf { cause -> cause !== current }
        }
        return chain
    }

    private companion object {

        /** The profile `src/test/resources/application-test.properties` is written for. */
        const val TEST_PROFILE: String = "test"

        /** The bean names the component scan gives the three Exposed implementations. */
        const val BOOKMARK_REPOSITORY_BEAN_NAME: String = "exposedBookmarkRepository"
        const val ORDERING_REPOSITORY_BEAN_NAME: String = "exposedBookmarkOrderingRepository"
        const val UNION_QUERY_BEAN_NAME: String = "exposedBookmarksUnionQuery"

        const val METHOD_GET: String = "GET"
        const val METHOD_POST: String = "POST"
        const val METHOD_PUT: String = "PUT"
        const val METHOD_DELETE: String = "DELETE"

        /** The prefix-relative paths the module is handed, per `handlers.clj:18-25`. */
        const val LIST_PATH: String = "/"
        const val ORDERING_PATH: String = "/ordering"

        /**
         * The item path both parameterized operations publish, patterns included.
         *
         * Written out rather than read from `BookmarkTargets.WIRE_NAMES`, so this assertion states
         * the contract the module must publish instead of recomputing it from the same source and
         * agreeing with itself. `{model}` is `Models` as `->matching-regex` joins an `:enum`'s
         * children (`src/metabase/bookmarks/api.clj:14-17`,
         * `src/metabase/api/common/internal.clj:54-58`); `{id}` is `ms/PositiveInt`'s own
         * `:api/regex` (`src/metabase/util/malli/schema.clj:138-146`).
         */
        const val PUBLISHED_ITEM_PATH: String =
            "/{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}"

        const val REQUEST_CONTENT_TYPE_HEADER: String = "Content-Type"
        const val REQUEST_JSON_CONTENT_TYPE: String = "application/json"
        const val REQUEST_ACCEPT_HEADER: String = "Accept"

        /**
         * Every `Accept` value the retained stack answers identically — which is all of them.
         *
         * Four representatives rather than an exhaustive set: a concrete type no Jackson converter
         * can write (`text/plain`), a concrete type no converter in this context can write at all
         * (`application/xml`), the wildcard, and the type the module actually emits. The first two
         * are the values that produced a 406 before
         * `config/WebConfig.configureContentNegotiation` existed, and the last two are the controls
         * that prove the fix did not simply break negotiation for everyone.
         */
        val HOSTILE_ACCEPT_VALUES: List<String> =
            listOf("text/plain", "application/xml", "*/*", "application/json")

        /**
         * Request content types the retained parse rule REFUSES, so the body must not be bound.
         *
         * `^application/(.+?\+)?json` is matched against the raw header
         * (`src/metabase/server/middleware/json.clj:93-103`): `text/plain` fails it outright,
         * `application/x-www-form-urlencoded` fails it, and a casing variant fails it because the
         * retained regex carries no case-insensitive flag. Each therefore leaves the retained
         * endpoint with no body parameter at all.
         */
        val NON_JSON_REQUEST_CONTENT_TYPES: List<String> =
            listOf("text/plain", "text/plain;charset=UTF-8", "application/xml", "application/octet-stream")

        /**
         * Request content types the retained parse rule ADMITS, so the body must still be bound.
         *
         * The `(.+?\+)?` group is what makes a vendor `+json` type parse, and the match is a prefix
         * search, which is why parameters after the media type are irrelevant to it.
         */
        val JSON_REQUEST_CONTENT_TYPES: List<String> = listOf(
            "application/json",
            "application/json;charset=UTF-8",
            "application/vnd.api+json",
            "application/merge-patch+json",
        )

        /**
         * An `{id}` segment the route pattern admits and no `Long` can hold.
         *
         * All digits with a non-zero first digit, so `[1-9]\d*` --
         * `ms/PositiveInt`'s `:api/regex` (`src/metabase/util/malli/schema.clj:138-146`), which
         * `metabase.bookmarks.BookmarksModule` matches `{id}` against -- accepts it and the module
         * OWNS the request. It is the one route-parameter failure that still reaches the controller
         * through the module's own dispatch, on both implementations, which is what makes it the right
         * control for "the module still answers what it owns".
         */
        const val ID_WIDER_THAN_LONG: String = "99999999999999999999"

        /** Item ids, one per target, distinct so a mis-wired path variable cannot go unnoticed. */
        const val CARD_ID: Long = 11L
        const val DASHBOARD_ID: Long = 12L
        const val COLLECTION_ID: Long = 13L
        const val DOCUMENT_ID: Long = 14L
        const val EXPLORATION_ID: Long = 15L

        /** The two card types rows 13 and 14 turn on. */
        const val CARD_TYPE_QUESTION: String = "question"
        const val CARD_TYPE_MODEL: String = "model"

        /** Wire keys of the list row, from the closed `BookmarkResult` at `models/bookmark.clj:31-44`. */
        const val WIRE_KEY_ID: String = "id"
        const val WIRE_KEY_TYPE: String = "type"
        const val WIRE_KEY_ITEM_ID: String = "item_id"
        const val WIRE_KEY_NAME: String = "name"
        const val WIRE_KEY_CARD_TYPE: String = "card_type"
        const val WIRE_KEY_DISPLAY: String = "display"
        const val WIRE_KEY_IS_REMOTE_SYNCED: String = "is_remote_synced"

        /** Wire keys of the raw inserted row the create endpoint returns (`api.clj:58`). */
        const val WIRE_KEY_USER_ID: String = "user_id"
        const val WIRE_KEY_CREATED_AT: String = "created_at"

        /** The two top-level keys of the validation body, hyphen included -- no naming strategy applies. */
        const val WIRE_KEY_ERRORS: String = "errors"
        const val WIRE_KEY_SPECIFIC_ERRORS: String = "specific-errors"

        /** Frozen plain-text error bodies. */
        const val BODY_DUPLICATE: String = "Bookmark already exists"
        const val BODY_NOT_FOUND: String = "Not found."
        const val BODY_FORBIDDEN: String = "You don't have permissions to do that."

        /** Captured Malli `describe` and humanized strings, and the clause appended to the latter. */
        const val DESCRIBE_MODELS_ENUM: String =
            "enum of card, dashboard, collection, document, exploration"
        const val DESCRIBE_POSITIVE_INT: String = "value must be an integer greater than zero."
        const val DESCRIBE_ORDERINGS: String =
            "sequence of map where {:type -> <enum of card, dashboard, collection, document, " +
                "exploration>, :item_id -> <value must be an integer greater than zero.>}"
        const val MESSAGE_MODELS_ENUM: String =
            "should be either \"card\", \"dashboard\", \"collection\", \"document\" or \"exploration\""
        const val MESSAGE_MISSING_REQUIRED_KEY: String = "missing required key"
        const val MESSAGE_INVALID_TYPE: String = "invalid type"
        const val RECEIVED_CLAUSE: String = ", received: "

        const val STATUS_OK: Int = 200
        const val STATUS_NO_CONTENT: Int = 204
        const val STATUS_BAD_REQUEST: Int = 400
        const val STATUS_FORBIDDEN: Int = 403
        const val STATUS_NOT_FOUND: Int = 404

        /**
         * A refusal message for the content-validation contract.
         *
         * Written as an arbitrary sentence on purpose. The four strings the enterprise implementation can
         * throw are propagated rather than matched -- `ContentCheck.Rejected` carries whatever `ex-message`
         * returned -- so asserting one of them here would imply a coupling the boundary deliberately does
         * not have. What is asserted is that whatever text arrives is the text that reaches the wire.
         */
        const val CONTENT_REJECTION_MESSAGE: String =
            "Only metrics can be added to the Metrics collection"

        /** Bound on a cause-chain walk, so a self-referential chain cannot spin. */
        const val MAX_CAUSE_DEPTH: Int = 16
    }
}
