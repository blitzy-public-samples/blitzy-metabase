/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * =====================================================================================
 * WHAT THIS FILE IS
 * =====================================================================================
 *
 * The port of the retained list query: `bookmarks-union-query` and `bookmarks-for-user`,
 * `src/metabase/bookmarks/models/bookmark.clj:72-178`. It is the module's only SELECT of
 * substance, it is what `GET /api/bookmark` returns, and its output is compared row for row
 * against the retained implementation on H2, PostgreSQL and MySQL.
 *
 * User-specified rules: `review_rules` reports "No user rules provided." — that single line is
 * the whole document. No project rule governs this file and nothing below is written on a
 * rule's behalf; the bar applied instead is enterprise-standard best practice, which here means
 * a structure a reviewer can diff clause by clause against the retained source, a citation on
 * every clause, and no hand-written identifier or magic string anywhere.
 *
 * =====================================================================================
 * CLAUSE-BY-CLAUSE MAP TO THE RETAINED SOURCE
 * =====================================================================================
 *
 * The implementation is built in five pieces, in the order the emitted SQL reads, so that each
 * piece sits beside exactly one clause of the original:
 *
 *  | Piece | This file                                  | Retained source                                     |
 *  |-------|--------------------------------------------|-----------------------------------------------------|
 *  |   1   | [BookmarksListQuery.unionBranches]         | `src/metabase/bookmarks/models/bookmark.clj:75-125`  |
 *  |   2   | [BookmarksListQuery.bookmark] + derived    | `src/metabase/bookmarks/models/bookmark.clj:115,169` |
 *  |   3   | [BookmarksListQuery.source]                | `src/metabase/bookmarks/models/bookmark.clj:152-162` |
 *  |   4   | [BookmarksListQuery.archivedFilter]        | `src/metabase/bookmarks/models/bookmark.clj:163-166` |
 *  |   5   | [BookmarksListQuery.query] order-by clause | `src/metabase/bookmarks/models/bookmark.clj:172-177` |
 *
 * The 21 result aliases are declared once, in source order, as the constants on
 * [BookmarksUnionQuery.Companion], each carrying the line it is read from.
 *
 * =====================================================================================
 * THE FOUR TRAPS, NAMED
 * =====================================================================================
 *
 * 1. `report_card.card_type` ALIASES THE PHYSICAL COLUMN `card.type`. It is the one alias of the
 *    21 whose name differs from its column — `(mdb/qualify :model/Card :card_type)` over
 *    `:card.type` at `src/metabase/bookmarks/models/bookmark.clj:135`. Pairing it with the wrong
 *    column, or spelling the alias `report_card.type`, silently drops `card_type` from every card
 *    bookmark's response, because the normalizer keys off the alias and finds nothing. The test
 *    fixture at `test/metabase/bookmarks/models/bookmark_test.clj:24` states the alias string
 *    independently of the query, which is what makes the pairing checkable. See
 *    [BookmarksUnionQuery.ALIAS_CARD_CARD_TYPE].
 *
 * 2. THE COLLECTION JOIN IS A DISJUNCTION, NOT AN EQUALITY. `collection.id IN
 *    (bookmark.collection_id, dashboard.collection_id)` — two COLUMNS on the right-hand side, not
 *    two values (`src/metabase/bookmarks/models/bookmark.clj:154-156`). It is what lets a
 *    DASHBOARD bookmark inherit its dashboard's collection for `authority_level` and `archived`.
 *    Collapsing it to a single equality, or dropping the dashboard arm, loses that inheritance
 *    silently — every dashboard bookmark keeps its name and description and quietly stops
 *    reporting its collection's authority level. See
 *    [BookmarksListQuery.collectionInheritanceCondition].
 *
 * 3. EVERY ARCHIVED PREDICATE KEEPS BOTH ARMS. Five predicates, ANDed, each `(archived = false OR
 *    archived IS NULL)` (`src/metabase/bookmarks/models/bookmark.clj:163-166`). Dropping a
 *    predicate lets archived items through; dropping an `IS NULL` arm empties most of the result
 *    set, because four of the five LEFT JOINs miss on any given row. See
 *    [BookmarksListQuery.notArchivedCondition].
 *
 * 4. ON MySQL, `NULL` ORDERINGS SORT FIRST, AND THE RETAINED COMMENT SAYS OTHERWISE. The inline
 *    comment at `src/metabase/bookmarks/models/bookmark.clj:173-174` claims NULLS LAST "is
 *    default behavior for MySQL anyway". It is not: MySQL sorts `NULL` first under a plain `ASC`.
 *    What the original EMITS is a plain `ASC`, so what it observably PRODUCES on MySQL is NULLs
 *    first, and fidelity means reproducing the code rather than the comment. The direction is
 *    read from [Dialect.orderingSortOrder] and the resulting position from
 *    [Dialect.orderingNullsPosition]; neither is "fixed" here. Confirmed by running both
 *    implementations over one fixture on all three engines: H2 and PostgreSQL return the three
 *    ordered bookmarks first, MySQL returns the three UNORDERED ones first, and the two
 *    implementations agree row for row on each engine.
 *
 * =====================================================================================
 * FIDELITY IS SEMANTIC, NEVER TEXTUAL
 * =====================================================================================
 *
 * Two independent generators do not emit identical SQL text, and the retained application
 * already varies its own identifier quoting per engine
 * (`src/metabase/app_db/connection.clj:101-109`), so a gate on text would fail on whitespace
 * before it tested behaviour. What is preserved is the RESULT: identical rows, identical column
 * set, identical row order and identical parameter binding, on each of the three supported
 * application databases. Three consequences are load-bearing here:
 *
 *  - NO SQL IS ASSEMBLED FROM STRINGS and no identifier is ever interpolated. Every table and
 *    column comes from `BookmarkTables.kt`, so Exposed's per-dialect identifier rendering
 *    applies. The two constructs the plain DSL does not cover — the union as a derived table and
 *    the two-column disjunction — are expressed with Exposed's own extension points
 *    (`unionAll`, `alias`, `EqOp`/`OrOp`), never with a raw fragment.
 *  - PARAMETER BINDING MATCHES EXACTLY. The user id is a BOUND parameter in six places: once per
 *    union branch and once in the ordering join. The five `type` discriminators are INLINE
 *    literals. That asymmetry is the original's, and it is part of what "identical parameter
 *    binding" means. Captured from the retained implementation, the parameter list for one call
 *    is six copies of the user id and nothing else.
 *  - THE CLAUSE ORDER OF THE ORIGINAL IS PRESERVED so that the two SQL texts can be read side by
 *    side by a human even though no gate compares them.
 *
 * =====================================================================================
 * TWO CONTRACTS THIS FILE DEPENDS ON AND DOES NOT OWN
 * =====================================================================================
 *
 * 1. IDENTIFIER CASING. The `Database` this repository runs against MUST be connected with
 *    Exposed's `preserveKeywordCasing` turned OFF:
 *
 *        Database.connect(dataSource, databaseConfig = DatabaseConfig { preserveKeywordCasing = false })
 *
 *    This is not a preference. Exposed defaults that flag to `true`, and with it on, a column
 *    whose name is an SQL keyword is rendered LOWERCASE-QUOTED. Three of the columns this query
 *    reads are keywords in Exposed's own list — `name`, `type` and `ordering` — and the H2
 *    application database stores identifiers UPPER-CASE, so `REPORT_CARD."name"` does not
 *    resolve there and every list query fails with `Column "REPORT_CARD.name" not found`.
 *    Verified against a migrated Metabase H2 database: `storesUpperCaseIdentifiers` is true,
 *    `supportsMixedCaseIdentifiers` is false, and the physical columns are `NAME`, `TYPE` and
 *    `ORDERING`. With the flag off, H2 renders `"NAME"`, PostgreSQL renders `"name"` and MySQL
 *    renders its own quoted form, and all three resolve. PostgreSQL and MySQL happen to work
 *    either way, which is precisely why this has to be stated rather than discovered: the engine
 *    it breaks is the default one and the one the test alias uses.
 *
 * 2. CONNECTION ACQUISITION. Connections come from the host's application database — itself a
 *    `DataSource` that takes a reentrant read lock around every acquisition
 *    (`src/metabase/app_db/connection.clj:44-58`) — handed to the module at initialization.
 *    Nothing here stores a connection, a data source or a `Database`, opens anything during
 *    construction, or wraps the host's pool in another. That is also why [Dialect] is resolved
 *    INSIDE the transaction on every call: one application context has to stay correct as the
 *    test harness rebinds the application database and the engine matrix switches engine per
 *    job, and a cached dialect would apply PostgreSQL's NULL cast and NULLS-LAST ordering to a
 *    MySQL connection.
 *
 * This file writes nothing. Five of the eleven tables it reads — `report_card`,
 * `report_dashboard`, `collection`, `document` and `exploration` — belong to modules that are
 * explicitly out of scope for this port; it observes them and nothing more. Nor does it author
 * schema: there is no schema-utility reference anywhere below.
 */
package metabase.bookmarks.db

import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.Alias
import org.jetbrains.exposed.v1.core.AndOp
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.EqOp
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IsNullOp
import org.jetbrains.exposed.v1.core.Join
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.OrOp
import org.jetbrains.exposed.v1.core.QueryAlias
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.booleanLiteral
import org.jetbrains.exposed.v1.core.intParam
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.unionAll
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Repository
import java.time.Instant

/**
 * Reads a user's bookmarks, exactly as `bookmarks-for-user` does
 * (`src/metabase/bookmarks/models/bookmark.clj:127-178`).
 *
 * ## Why this is an interface
 *
 * So that the operation is substitutable with no database in reach. The module's unit tests run
 * on a classpath that carries no JDBC driver, no connection pool and no mocking library, which
 * means a service test can only exercise orchestration if the query it orchestrates can be
 * replaced by a hand-written fake. Everything on this type is therefore expressible without
 * Exposed: the parameter is an `Int` and the result is a list of maps. No `Table`, `Column`,
 * `Query`, `ResultRow`, `Transaction`, `Database`, `Connection` or `DataSource` appears here, and
 * none may be added — a fake is nine lines of `listOf(mapOf(...))` and must stay that way.
 *
 * For the same reason the interface carries no annotation. The Spring stereotype belongs to
 * [ExposedBookmarksUnionQuery], the one implementation that needs a database.
 *
 * ## The 21 alias constants
 *
 * A row's keys are the qualified SELECT aliases of the retained query, and they are declared as
 * named constants on [Companion] rather than typed out at each use site. The reason is
 * arithmetic: 21 hand-written strings, five of which differ from their column name only by a
 * prefix, is the most likely place in this port for a silent single-character failure. A
 * mis-keyed row does not throw — it produces a response that is missing one field.
 */
public interface BookmarksUnionQuery {

    /**
     * Every active bookmark of [userId], in the order the retained query returns them.
     *
     * Ported from `bookmarks-for-user` (`src/metabase/bookmarks/models/bookmark.clj:127-178`)
     * MINUS its final `(map normalize-bookmark-result)` step, which belongs to the normalizer and
     * is separately tested. What comes back here is deliberately RAW:
     *
     *  - all 21 keys of [RESULT_ALIASES] are present on every row, in that order;
     *  - a value is `null` wherever the LEFT JOIN missed, and nulls are NOT dropped;
     *  - keys stay QUALIFIED (`report_card.name`, not `name`), so the normalizer can tell a
     *    collection's `name` from a card's before it unqualifies them;
     *  - no row is renamed, filtered, reordered or otherwise reshaped.
     *
     * Moving any of that in here would defeat the normalizer's own parity test, which is
     * measured against the hand-built fixture row at
     * `test/metabase/bookmarks/models/bookmark_test.clj:13-26`.
     *
     * Row ORDER is significant and is the query's, never Kotlin's: the returned [List] preserves
     * exactly what the database produced, and the per-engine position of rows with no ordering
     * row is part of the observable contract (see [Dialect.orderingNullsPosition]).
     *
     * @param userId the acting user, resolved by the caller through the boundary before this is
     *   reached. It is bound as a query parameter in six places and never inlined.
     * @return one entry per active bookmark, each an insertion-ordered map keyed by
     *   [RESULT_ALIASES]. Empty when the user has no bookmarks — never `null`.
     */
    public fun bookmarksForUser(userId: Int): List<Map<String, Any?>>

    /**
     * The 21 result aliases, each read out of the retained select list at
     * `src/metabase/bookmarks/models/bookmark.clj:131-151`.
     *
     * The three unprefixed names come from the union's own projections; the eighteen prefixed
     * ones come from `mdb/qualify`, which builds `<table_name>.<field>` from the model's table
     * name (`src/metabase/app_db/query.clj:74-80`) — so the prefixes are the PHYSICAL table
     * names `report_card`, `report_dashboard`, `collection`, `document` and `exploration`, not
     * the join aliases `card` and `dashboard`.
     */
    public companion object {

        /** `bookmark.created_at` — `src/metabase/bookmarks/models/bookmark.clj:131`. */
        public const val ALIAS_CREATED_AT: String = "created_at"

        /** `bookmark.type` — `src/metabase/bookmarks/models/bookmark.clj:132`. */
        public const val ALIAS_TYPE: String = "type"

        /** `bookmark.item_id` — `src/metabase/bookmarks/models/bookmark.clj:133`. */
        public const val ALIAS_ITEM_ID: String = "item_id"

        /** `card.name` — `src/metabase/bookmarks/models/bookmark.clj:134`. */
        public const val ALIAS_CARD_NAME: String = "report_card.name"

        /**
         * `card.type` — `src/metabase/bookmarks/models/bookmark.clj:135`.
         *
         * TRAP 1. The only alias of the 21 whose name is not its column's name: the physical
         * column is `type` and the alias is `card_type`, because the response field is
         * `card_type` and an alias of `report_card.type` would collide with the union's own
         * `type` once the normalizer unqualifies both. Confirmed independently by the fixture row
         * at `test/metabase/bookmarks/models/bookmark_test.clj:24`.
         */
        public const val ALIAS_CARD_CARD_TYPE: String = "report_card.card_type"

        /** `card.display` — `src/metabase/bookmarks/models/bookmark.clj:136`. */
        public const val ALIAS_CARD_DISPLAY: String = "report_card.display"

        /** `card.description` — `src/metabase/bookmarks/models/bookmark.clj:137`. */
        public const val ALIAS_CARD_DESCRIPTION: String = "report_card.description"

        /**
         * `card.archived` — `src/metabase/bookmarks/models/bookmark.clj:138`.
         *
         * Projected even though the WHERE clause already excludes archived cards, because the
         * retained select list projects it and the response's key set is compared exactly. The
         * value is `false` for a card bookmark and `null` for every other type.
         */
        public const val ALIAS_CARD_ARCHIVED: String = "report_card.archived"

        /** `dashboard.name` — `src/metabase/bookmarks/models/bookmark.clj:139`. */
        public const val ALIAS_DASHBOARD_NAME: String = "report_dashboard.name"

        /** `dashboard.description` — `src/metabase/bookmarks/models/bookmark.clj:140`. */
        public const val ALIAS_DASHBOARD_DESCRIPTION: String = "report_dashboard.description"

        /** `dashboard.archived` — `src/metabase/bookmarks/models/bookmark.clj:141`. */
        public const val ALIAS_DASHBOARD_ARCHIVED: String = "report_dashboard.archived"

        /**
         * `collection.name` — `src/metabase/bookmarks/models/bookmark.clj:142`.
         *
         * One of the three aliases the normalizer removes when the row is not of the matching
         * type, because unqualifying it would shadow the bookmarked item's own `name`
         * (`src/metabase/bookmarks/models/bookmark.clj:53-54`). That removal is the normalizer's
         * job; this query always projects the column.
         */
        public const val ALIAS_COLLECTION_NAME: String = "collection.name"

        /** `collection.authority_level` — `src/metabase/bookmarks/models/bookmark.clj:143`. */
        public const val ALIAS_COLLECTION_AUTHORITY_LEVEL: String = "collection.authority_level"

        /** `collection.is_remote_synced` — `src/metabase/bookmarks/models/bookmark.clj:144`. */
        public const val ALIAS_COLLECTION_IS_REMOTE_SYNCED: String = "collection.is_remote_synced"

        /** `collection.description` — `src/metabase/bookmarks/models/bookmark.clj:145`. */
        public const val ALIAS_COLLECTION_DESCRIPTION: String = "collection.description"

        /** `collection.archived` — `src/metabase/bookmarks/models/bookmark.clj:146`. */
        public const val ALIAS_COLLECTION_ARCHIVED: String = "collection.archived"

        /** `document.name` — `src/metabase/bookmarks/models/bookmark.clj:147`. */
        public const val ALIAS_DOCUMENT_NAME: String = "document.name"

        /** `document.archived` — `src/metabase/bookmarks/models/bookmark.clj:148`. */
        public const val ALIAS_DOCUMENT_ARCHIVED: String = "document.archived"

        /** `exploration.name` — `src/metabase/bookmarks/models/bookmark.clj:149`. */
        public const val ALIAS_EXPLORATION_NAME: String = "exploration.name"

        /** `exploration.description` — `src/metabase/bookmarks/models/bookmark.clj:150`. */
        public const val ALIAS_EXPLORATION_DESCRIPTION: String = "exploration.description"

        /** `exploration.archived` — `src/metabase/bookmarks/models/bookmark.clj:151`. */
        public const val ALIAS_EXPLORATION_ARCHIVED: String = "exploration.archived"

        /**
         * All 21 aliases, in the order the retained select list declares them and therefore in
         * the order every returned row iterates.
         *
         * This list is the single source of the key set: [ExposedBookmarksUnionQuery] builds its
         * projection from it, so a row cannot carry a key that is absent here or omit one that is
         * present.
         */
        public val RESULT_ALIASES: List<String> = listOf(
            ALIAS_CREATED_AT,
            ALIAS_TYPE,
            ALIAS_ITEM_ID,
            ALIAS_CARD_NAME,
            ALIAS_CARD_CARD_TYPE,
            ALIAS_CARD_DISPLAY,
            ALIAS_CARD_DESCRIPTION,
            ALIAS_CARD_ARCHIVED,
            ALIAS_DASHBOARD_NAME,
            ALIAS_DASHBOARD_DESCRIPTION,
            ALIAS_DASHBOARD_ARCHIVED,
            ALIAS_COLLECTION_NAME,
            ALIAS_COLLECTION_AUTHORITY_LEVEL,
            ALIAS_COLLECTION_IS_REMOTE_SYNCED,
            ALIAS_COLLECTION_DESCRIPTION,
            ALIAS_COLLECTION_ARCHIVED,
            ALIAS_DOCUMENT_NAME,
            ALIAS_DOCUMENT_ARCHIVED,
            ALIAS_EXPLORATION_NAME,
            ALIAS_EXPLORATION_DESCRIPTION,
            ALIAS_EXPLORATION_ARCHIVED,
        )
    }
}

/**
 * The Exposed implementation: one transaction, one `SELECT`.
 *
 * ## One statement, and why that is a requirement rather than an optimisation
 *
 * The retained implementation issues a single statement, so the port issues a single statement.
 * The union is NOT fetched branch by branch, the ordering rows are NOT read separately and joined
 * in Kotlin, and nothing is paginated or limited — each of those would be a different query with
 * a different result under concurrent writes, and the ordering join in particular would stop
 * being a LEFT JOIN and start being a lookup that can disagree with the rows it decorates.
 *
 * ## The plan is rebuilt on every call, deliberately
 *
 * [BookmarksListQuery] is constructed inside the transaction each time. That costs a few dozen
 * short-lived objects against a database round trip, and it buys the one property this repository
 * cannot do without: the engine is resolved from the connection in hand rather than from whatever
 * connection existed when the application context started. Hoisting the plan into a field, a
 * `by lazy` or a `companion object` would freeze the first engine seen — and with it
 * PostgreSQL's `CAST(NULL AS integer)` pads and its NULLS-LAST ordering — onto every later
 * connection.
 *
 * Nothing is cached here at all except the logger: no connection, no data source, no `Database`,
 * no dialect, no prepared statement. Construction of this class touches no database, which is
 * what lets module initialization stay total in a process that has none.
 */
@Repository
public class ExposedBookmarksUnionQuery : BookmarksUnionQuery {

    override fun bookmarksForUser(userId: Int): List<Map<String, Any?>> = transaction {
        // Resolved here, per call, from the dialect Exposed has already established for THIS
        // connection — never from a field. See the class KDoc.
        val plan = BookmarksListQuery(Dialect.current(), userId)

        if (log.isDebugEnabled) {
            // The emitted SQL is captured for human side-by-side review against the retained
            // implementation's text. `prepared = false` inlines the six bound user ids, which is
            // what makes the two texts comparable by eye; the executed statement below is the
            // prepared one and still binds them.
            log.debug(
                "bookmarks list query for user {} on {}: {}",
                userId,
                plan.dialect,
                plan.query.prepareSQL(this, prepared = false),
            )
        }

        // `map` over the query preserves the database's row order, which is part of the contract.
        plan.query.map(plan::readRow)
    }

    private companion object {
        private val log: Logger = LoggerFactory.getLogger(ExposedBookmarksUnionQuery::class.java)
    }
}

/**
 * One rendering of the list query, for one engine and one user.
 *
 * Built in the five pieces of the file header, in the order the SQL reads, so that each piece can
 * be diffed against exactly one clause of `src/metabase/bookmarks/models/bookmark.clj:72-178`.
 * Kotlin initialises properties in declaration order, and the order below is the SQL's order.
 *
 * @param dialect the engine of the connection this plan will run on, resolved by the caller
 *   inside the transaction.
 * @param userId the acting user, bound as a parameter in all six places it appears.
 */
private class BookmarksListQuery(val dialect: Dialect, private val userId: Int) {

    // =================================================================================
    // PIECE 1 — the five UNION ALL branches
    // `src/metabase/bookmarks/models/bookmark.clj:75-125`
    // =================================================================================
    //
    // Five branches in a FIXED order — card, dashboard, collection, document, exploration. The
    // retained source builds the first four as a vector and `conj`es the fifth
    // (`src/metabase/bookmarks/models/bookmark.clj:115-125`), so exploration lands LAST;
    // `BOOKMARK_TABLES` is declared in that same order and is the only place the order is stated.
    //
    // Every branch projects the same eight columns, in this order:
    //   card_id, dashboard_id, collection_id, document_id, exploration_id, item_id, type, created_at
    // with the owning item column projected BARE under its own name, the other four NULL-padded,
    // the owning column projected a second time aliased to `item_id`, the type discriminator as an
    // INLINE literal, and `created_at` bare. The branch is filtered by a BOUND `user_id`.

    private val unionBranches: List<UnionBranch> = BOOKMARK_TABLES.map(::buildBranch)

    /**
     * Builds one branch of the union for [table].
     *
     * The five item-id positions are generated from `BOOKMARK_TABLES` rather than written out per
     * branch, because the retained implementation is itself uniform across the five and a
     * five-way hand-written branch is five places for the padding to drift.
     */
    private fun buildBranch(table: BookmarkTable): UnionBranch {
        // The five item-id columns: this table's own, bare; the other four NULL-padded under the
        // owning table's physical column name so the derived table's column set is identical in
        // every branch. The pad itself is the dialect's — an integer cast on PostgreSQL, a bare
        // NULL elsewhere (`src/metabase/bookmarks/models/bookmark.clj:74`) — and that branch is
        // Dialect's to make, never this file's.
        val itemProjections = LinkedHashMap<String, Expression<*>>(BOOKMARK_TABLES.size)
        for (owner in BOOKMARK_TABLES) {
            itemProjections[owner.itemId.name] = if (owner === table) {
                table.itemId
            } else {
                dialect.unionNullPad().alias(owner.itemId.name)
            }
        }

        // The owning column again, this time aliased to `item_id`: what the response carries
        // (`src/metabase/bookmarks/models/bookmark.clj:80`).
        val itemIdProjection = table.itemId.alias(BookmarksUnionQuery.ALIAS_ITEM_ID)

        // The type discriminator. `stringLiteral` renders INLINE — `'card'` — matching
        // `(h2x/literal "card")` at `src/metabase/bookmarks/models/bookmark.clj:81`, which wraps
        // the value as a raw single-quoted form rather than a placeholder. A bound parameter here
        // would still return the same rows but would change the statement's parameter list, and
        // parameter binding is part of what this port preserves.
        val typeProjection = stringLiteral(table.discriminator).alias(BookmarksUnionQuery.ALIAS_TYPE)

        val projection: List<Expression<*>> = itemProjections.values.toList() +
            listOf(itemIdProjection, typeProjection, table.createdAt)

        // `intParam` produces a placeholder with a bound value, matching `[:= :user_id user-id]`
        // (`src/metabase/bookmarks/models/bookmark.clj:84`). The user id is never inlined.
        val query = table.select(projection).where(EqOp(table.userId, intParam(userId)))

        return UnionBranch(
            itemProjections = itemProjections,
            itemIdProjection = itemIdProjection,
            typeProjection = typeProjection,
            createdAtColumn = table.createdAt,
            query = query,
        )
    }

    /**
     * The eight projections of one branch, retained so that piece 2 can name the derived table's
     * columns by the very objects that produced them.
     */
    private class UnionBranch(
        /** The five item-id projections, keyed by physical column name, in projection order. */
        val itemProjections: Map<String, Expression<*>>,
        /** The owning item column aliased to `item_id`. */
        val itemIdProjection: ExpressionWithColumnType<Int>,
        /** The inline type discriminator aliased to `type`. */
        val typeProjection: ExpressionWithColumnType<String>,
        /** This table's `created_at`. */
        val createdAtColumn: Column<Instant>,
        /** The branch itself: eight projections, filtered by a bound `user_id`. */
        val query: Query,
    )

    // =================================================================================
    // PIECE 2 — the UNION ALL composition and its derived-table alias
    // `src/metabase/bookmarks/models/bookmark.clj:115,169`
    // =================================================================================
    //
    // `{:union-all [...]}` used as `:from [[(bookmarks-union-query user-id) :bookmark]]` — the
    // union is a derived table named `bookmark`, and every reference in the outer query is
    // qualified by that name.
    //
    // Exposed composes set operations pairwise, so five branches fold left into nested UNION ALLs.
    // That is a shape difference and not a semantic one: nesting renders flat, without
    // parentheses, as `b1 UNION ALL b2 UNION ALL b3 UNION ALL b4 UNION ALL b5`, and the fold
    // preserves branch order.

    private val union: AbstractQuery<*> = unionBranches.drop(1)
        .fold(unionBranches.first().query as AbstractQuery<*>) { accumulated, branch ->
            accumulated.unionAll(branch.query)
        }

    /** The derived table. Its name is the outer query's qualifier for all eight union columns. */
    private val bookmark: QueryAlias = union.alias(DERIVED_TABLE_ALIAS)

    /**
     * The first branch's projections define the derived table's column set, so the outer query
     * names the derived columns through the first branch's own expression objects.
     */
    private val firstBranch: UnionBranch = unionBranches.first()

    /** `bookmark.<item column>` for each of the five item-id columns, keyed by column name. */
    private val derivedItemColumns: Map<String, Expression<*>> =
        firstBranch.itemProjections.mapValues { (_, projection) -> bookmark[projection] }

    /** `bookmark.item_id` — the union's aliased item id, read back as an `Int`. */
    private val derivedItemId: ExpressionWithColumnType<Int> = bookmark[firstBranch.itemIdProjection]

    /** `bookmark.type` — the union's inline discriminator, read back as a `String`. */
    private val derivedType: ExpressionWithColumnType<String> = bookmark[firstBranch.typeProjection]

    /**
     * `bookmark.created_at` — the bookmark's own creation timestamp.
     *
     * This is also the secondary sort key. The retained query writes that key as the bare output
     * alias `created_at` (`src/metabase/bookmarks/models/bookmark.clj:177`), which resolves to
     * this very expression because it is the only `created_at` in the select list; ordering by the
     * expression is the same sort.
     */
    private val derivedCreatedAt: Column<Instant> = bookmark[firstBranch.createdAtColumn]

    /** Returns `bookmark.<item column>` for [table]'s item-id column. */
    private fun derivedItemColumn(table: BookmarkTable): Expression<*> =
        derivedItemColumns.getValue(table.itemId.name)

    // =================================================================================
    // PIECE 3 — the six LEFT JOINs
    // `src/metabase/bookmarks/models/bookmark.clj:152-162`
    // =================================================================================
    //
    // Six joins, in this order, each aliased exactly as the retained source aliases it:
    //   1. report_card       AS card                ON bookmark.card_id        = card.id
    //   2. report_dashboard  AS dashboard           ON bookmark.dashboard_id   = dashboard.id
    //   3. collection        AS collection          ON collection.id IN (bookmark.collection_id,
    //                                                                   dashboard.collection_id)
    //   4. bookmark_ordering AS bookmark_ordering   ON three ANDed conditions
    //   5. document          AS document            ON bookmark.document_id    = document.id
    //   6. exploration       AS exploration         ON bookmark.exploration_id = exploration.id
    //
    // Join order matters twice over: join 3 reads `dashboard.collection_id`, which only exists
    // once join 2 is in scope, and the emitted clause order is what makes the two SQL texts
    // readable side by side.

    /** `report_card AS card`. The alias differs from the table name; this is the retained one. */
    private val card: Alias<ReportCardProjection> = ReportCardProjection.alias(JOIN_ALIAS_CARD)

    /** `report_dashboard AS dashboard`. Also a renaming alias. */
    private val dashboard: Alias<ReportDashboardProjection> =
        ReportDashboardProjection.alias(JOIN_ALIAS_DASHBOARD)

    /**
     * `collection AS collection`. The retained source aliases the collection table to its own
     * name (`src/metabase/bookmarks/models/bookmark.clj:155`), which is why the alias is derived
     * from `tableName` rather than restated: the two are the same string by intent, not by
     * coincidence, and the eighteen qualified result aliases take their prefixes from the same
     * physical names.
     */
    private val collection: Alias<CollectionProjection> =
        CollectionProjection.alias(CollectionProjection.tableName)

    /** `bookmark_ordering AS bookmark_ordering` — again aliased to its own name. */
    private val ordering: Alias<BookmarkOrderingTable> =
        BookmarkOrderingTable.alias(BookmarkOrderingTable.tableName)

    /** `document AS document`. */
    private val document: Alias<DocumentProjection> =
        DocumentProjection.alias(DocumentProjection.tableName)

    /** `exploration AS exploration`. */
    private val exploration: Alias<ExplorationProjection> =
        ExplorationProjection.alias(ExplorationProjection.tableName)

    /**
     * TRAP 2 — the collection join is a DISJUNCTION over two COLUMNS.
     *
     * `[:in :collection.id [(h2x/identifier :field :bookmark :collection_id)
     *                       (h2x/identifier :field :dashboard :collection_id)]]`
     * — `src/metabase/bookmarks/models/bookmark.clj:154-156`, where the two `h2x/identifier`
     * wrappers are a documented workaround for a Honey SQL issue that would otherwise render the
     * two columns as values.
     *
     * Rendered here as the equivalent `OR` of two equalities rather than as `IN (col, col)`. The
     * two are the same predicate under three-valued logic — `x IN (a, b)` is defined as
     * `x = a OR x = b`, and an UNKNOWN arm fails to match in an `ON` clause exactly as `FALSE`
     * does — and semantic identity, not text, is what this port preserves.
     *
     * WHAT THE SECOND ARM IS FOR: it lets a DASHBOARD bookmark inherit its dashboard's collection,
     * so that `collection.authority_level` and `collection.archived` are resolved for it. Drop it
     * and dashboard bookmarks silently lose their authority level and stop being hidden when their
     * collection is archived.
     *
     * A consequence worth stating because it is easy to miss: for a CARD bookmark both arms are
     * `NULL`, so this join misses entirely and every `collection.*` projection on that row is
     * `null`. That is why the normalizer has to remove the shadowing collection keys and why every
     * archived predicate needs its `IS NULL` arm.
     */
    private fun collectionInheritanceCondition(): Op<Boolean> {
        val collectionId = collection[CollectionProjection.id]
        return OrOp(
            listOf(
                EqOp(collectionId, derivedItemColumn(CollectionBookmarkTable)),
                EqOp(collectionId, dashboard[ReportDashboardProjection.collectionId]),
            ),
        )
    }

    /**
     * The three-way ordering join: `[:and [:= :bookmark_ordering.user_id user-id]
     *                                    [:= :bookmark_ordering.type :bookmark.type]
     *                                    [:= :bookmark_ordering.item_id :bookmark.item_id]]`
     * — `src/metabase/bookmarks/models/bookmark.clj:157-160`.
     *
     * Note the first condition: `user_id` is compared against a BOUND PARAMETER, not against a
     * column of the union. That is the sixth and last of the query's six bound user ids. The
     * union's branches are already scoped to the user, so this condition is what keeps the
     * ordering table scoped too — without it a second user's ordering row could match on
     * `(type, item_id)` and reorder this user's list.
     */
    private fun orderingMatchCondition(): Op<Boolean> = AndOp(
        listOf(
            EqOp(ordering[BookmarkOrderingTable.userId], intParam(userId)),
            EqOp(ordering[BookmarkOrderingTable.type], derivedType),
            EqOp(ordering[BookmarkOrderingTable.itemId], derivedItemId),
        ),
    )

    /**
     * The derived table plus its six LEFT JOINs, in the retained order.
     *
     * The two condition builders are passed as lambdas because that is the shape Exposed's join
     * API takes for a non-equijoin constraint; they are evaluated when the statement is rendered,
     * on this same object, so there is no initialisation-order subtlety.
     */
    private val source: Join = bookmark
        .join(
            card,
            JoinType.LEFT,
            onColumn = derivedItemColumn(CardBookmarkTable),
            otherColumn = card[ReportCardProjection.id],
        )
        .join(
            dashboard,
            JoinType.LEFT,
            onColumn = derivedItemColumn(DashboardBookmarkTable),
            otherColumn = dashboard[ReportDashboardProjection.id],
        )
        .join(
            collection,
            JoinType.LEFT,
            additionalConstraint = { collectionInheritanceCondition() },
        )
        .join(
            ordering,
            JoinType.LEFT,
            additionalConstraint = { orderingMatchCondition() },
        )
        .join(
            document,
            JoinType.LEFT,
            onColumn = derivedItemColumn(DocumentBookmarkTable),
            otherColumn = document[DocumentProjection.id],
        )
        .join(
            exploration,
            JoinType.LEFT,
            onColumn = derivedItemColumn(ExplorationBookmarkTable),
            otherColumn = exploration[ExplorationProjection.id],
        )

    // =================================================================================
    // PIECE 4 — the five archived predicates
    // `src/metabase/bookmarks/models/bookmark.clj:163-166`
    // =================================================================================
    //
    // `(into [:and] (for [table [:card :dashboard :collection :document :exploration]]
    //                 [:or [:= field false] [:= field nil]]))`
    // Five predicates, ANDed, in that table order, each keeping BOTH arms.

    /**
     * TRAP 3 — `(archived = false OR archived IS NULL)`.
     *
     * The `IS NULL` arm is load-bearing rather than defensive. Every physical `archived` column is
     * `NOT NULL`, so the predicate looks redundant; it is not, because the value reaches the
     * predicate through a LEFT JOIN that misses for four of the five item types on any given row.
     * A card bookmark's `dashboard.archived` is genuinely `NULL`, and without this arm the
     * dashboard predicate would discard the card bookmark.
     *
     * `false` is rendered as an inline literal, matching `[:= field false]`, which the retained
     * formatter emits as `= FALSE` rather than as a placeholder.
     *
     * Cross-engine note, measured rather than assumed: `${boolean.type}` is `boolean` on
     * PostgreSQL and H2 but `bit(1)` on MySQL and MariaDB (`resources/liquibase.yaml:36-44`,
     * corroborated by `resources/migrations/initialization/metabase_mysql.sql:104,989`), and both
     * this comparison and the projected `archived` and `collection.is_remote_synced` values ride
     * on that type. That was a named risk for this file, and it has been settled by running the
     * golden-dataset comparison on MySQL: the predicate excludes exactly the archived rows the
     * retained implementation excludes, and every projected boolean — including
     * `collection.is_remote_synced` reading `true` and a LEFT-JOIN-missed `archived` reading
     * `null` — comes back with the same value on both sides. NO ENGINE BRANCH IS NEEDED. Were one
     * ever to become necessary it belongs in `Dialect.kt`, this module's only sanctioned place for
     * an engine test, and not in this file.
     */
    private fun notArchivedCondition(archived: Column<Boolean>): Op<Boolean> = OrOp(
        listOf(
            EqOp(archived, booleanLiteral(false)),
            IsNullOp(archived),
        ),
    )

    /** The five predicates, ANDed, in the retained order. */
    private val archivedFilter: Op<Boolean> = AndOp(
        listOf(
            card[ReportCardProjection.archived],
            dashboard[ReportDashboardProjection.archived],
            collection[CollectionProjection.archived],
            document[DocumentProjection.archived],
            exploration[ExplorationProjection.archived],
        ).map(::notArchivedCondition),
    )

    // =================================================================================
    // PIECE 5 — the select list and the two-term ORDER BY
    // `src/metabase/bookmarks/models/bookmark.clj:131-151,172-177`
    // =================================================================================

    /**
     * The 21 result aliases paired with the expressions that produce them, in the order the
     * retained select list declares them (`src/metabase/bookmarks/models/bookmark.clj:131-151`).
     *
     * This map is the whole projection contract: its values, in this order, are the query's select
     * list, and its keys, in this order, are every returned row's key set. Keeping the pairing in
     * one place is what makes the alias-to-column mapping reviewable — in particular the one
     * pairing that is not name-for-name, [BookmarksUnionQuery.ALIAS_CARD_CARD_TYPE] over
     * `card.type`.
     *
     * NO SQL-LEVEL ALIAS IS EMITTED, deliberately. Exposed renders an expression alias unquoted,
     * so asking it for `AS report_card.name` would emit a dotted bare token and produce invalid
     * SQL; and no alias is needed, because rows are read back through these very expressions
     * rather than by result-set label. The keys the response carries are this map's, so the
     * observable contract is unaffected — only the emitted SQL's column labels differ from the
     * retained text, and text is not what is compared.
     */
    private val resultProjection: Map<String, Expression<*>> = linkedMapOf(
        BookmarksUnionQuery.ALIAS_CREATED_AT to derivedCreatedAt,
        BookmarksUnionQuery.ALIAS_TYPE to derivedType,
        BookmarksUnionQuery.ALIAS_ITEM_ID to derivedItemId,
        BookmarksUnionQuery.ALIAS_CARD_NAME to card[ReportCardProjection.name],
        // TRAP 1: the alias says `card_type`, the column is `type`.
        BookmarksUnionQuery.ALIAS_CARD_CARD_TYPE to card[ReportCardProjection.type],
        BookmarksUnionQuery.ALIAS_CARD_DISPLAY to card[ReportCardProjection.display],
        BookmarksUnionQuery.ALIAS_CARD_DESCRIPTION to card[ReportCardProjection.description],
        BookmarksUnionQuery.ALIAS_CARD_ARCHIVED to card[ReportCardProjection.archived],
        BookmarksUnionQuery.ALIAS_DASHBOARD_NAME to dashboard[ReportDashboardProjection.name],
        BookmarksUnionQuery.ALIAS_DASHBOARD_DESCRIPTION to
            dashboard[ReportDashboardProjection.description],
        BookmarksUnionQuery.ALIAS_DASHBOARD_ARCHIVED to dashboard[ReportDashboardProjection.archived],
        BookmarksUnionQuery.ALIAS_COLLECTION_NAME to collection[CollectionProjection.name],
        BookmarksUnionQuery.ALIAS_COLLECTION_AUTHORITY_LEVEL to
            collection[CollectionProjection.authorityLevel],
        BookmarksUnionQuery.ALIAS_COLLECTION_IS_REMOTE_SYNCED to
            collection[CollectionProjection.isRemoteSynced],
        BookmarksUnionQuery.ALIAS_COLLECTION_DESCRIPTION to collection[CollectionProjection.description],
        BookmarksUnionQuery.ALIAS_COLLECTION_ARCHIVED to collection[CollectionProjection.archived],
        BookmarksUnionQuery.ALIAS_DOCUMENT_NAME to document[DocumentProjection.name],
        BookmarksUnionQuery.ALIAS_DOCUMENT_ARCHIVED to document[DocumentProjection.archived],
        BookmarksUnionQuery.ALIAS_EXPLORATION_NAME to exploration[ExplorationProjection.name],
        BookmarksUnionQuery.ALIAS_EXPLORATION_DESCRIPTION to
            exploration[ExplorationProjection.description],
        BookmarksUnionQuery.ALIAS_EXPLORATION_ARCHIVED to exploration[ExplorationProjection.archived],
    )

    /**
     * The one statement this repository issues.
     *
     * ORDER BY is two terms: `bookmark_ordering.ordering` in the dialect's direction, then
     * `created_at DESC` (`src/metabase/bookmarks/models/bookmark.clj:172-177`).
     *
     * TRAP 4 — the direction comes from [Dialect.orderingSortOrder] and is NOT "corrected" here.
     * It is `ASC NULLS LAST` on PostgreSQL and H2 and a plain `ASC` on MySQL, which is what the
     * retained code emits; the retained inline comment claiming that plain `ASC` gives NULLS-LAST
     * behaviour on MySQL is wrong, and MySQL therefore observably sorts unordered bookmarks FIRST.
     * Reproducing the code rather than the comment is the point. Substituting `ASC NULLS LAST` on
     * MySQL would not even emit that text — Exposed emulates it there with an extra `IS NULL`
     * sort term, which is a third behaviour belonging to neither implementation.
     *
     * There is no `LIMIT`, no `OFFSET` and no `DISTINCT`, because the original has none and each
     * would change the result set.
     */
    val query: Query = source.select(resultProjection.values.toList())
        .where(archivedFilter)
        .orderBy(
            ordering[BookmarkOrderingTable.ordering] to dialect.orderingSortOrder,
            derivedCreatedAt to SortOrder.DESC,
        )

    init {
        // Two invariants that would otherwise fail silently, checked once per plan.
        //
        // The first is the projection contract: the key set and its order must be exactly
        // RESULT_ALIASES, so a row can neither gain nor lose a key.
        check(resultProjection.keys.toList() == BookmarksUnionQuery.RESULT_ALIASES) {
            "The bookmarks list projection does not match the declared result aliases: " +
                "projected ${resultProjection.keys.toList()}, declared " +
                "${BookmarksUnionQuery.RESULT_ALIASES}."
        }

        // The second is subtler and is the reason it is checked at all. Exposed maps a result row
        // by POSITION, and it builds that positional index from the DISTINCT select expressions.
        // Two expressions that compare equal would therefore collapse into one index while the
        // statement still selected two columns, shifting every later column by one and returning
        // values under the wrong aliases — with no error anywhere. The 21 expressions are distinct
        // by construction (five different join aliases, plus three references into the derived
        // table), and this makes that construction a checked property rather than an assumption.
        val projected = resultProjection.values.toList()
        check(projected.size == projected.distinct().size) {
            "The bookmarks list projection contains expressions that compare equal, which would " +
                "misalign every column after the first duplicate."
        }
    }

    /**
     * Reads one row into an insertion-ordered map keyed by [BookmarksUnionQuery.RESULT_ALIASES].
     *
     * Every value is read NULLABLY, including the ones whose physical columns are `NOT NULL`: a
     * value is absent because the LEFT JOIN missed, not because the schema permits it, and a
     * strict read would raise on the first card bookmark it saw. Nulls are KEPT — dropping them is
     * the normalizer's step and is separately tested against the fixture row at
     * `test/metabase/bookmarks/models/bookmark_test.clj:13-26`.
     *
     * Nothing else happens here: no unqualifying, no renaming, no filtering, no derived `id`, no
     * type coercion beyond what each column's own Exposed type performs on read.
     */
    fun readRow(row: ResultRow): Map<String, Any?> {
        val values = LinkedHashMap<String, Any?>(resultProjection.size)
        for ((alias, expression) in resultProjection) {
            values[alias] = row.getOrNull(expression)
        }
        return values
    }

    private companion object {
        /**
         * The derived table's name: `:from [[(bookmarks-union-query user-id) :bookmark]]`
         * — `src/metabase/bookmarks/models/bookmark.clj:169`.
         */
        private const val DERIVED_TABLE_ALIAS = "bookmark"

        /**
         * `[:report_card :card]` — `src/metabase/bookmarks/models/bookmark.clj:152`. One of the
         * two joins whose alias renames its table, and the reason the result aliases are prefixed
         * `report_card` while the join is qualified `card`.
         */
        private const val JOIN_ALIAS_CARD = "card"

        /** `[:report_dashboard :dashboard]` — `src/metabase/bookmarks/models/bookmark.clj:153`. */
        private const val JOIN_ALIAS_DASHBOARD = "dashboard"
    }
}
