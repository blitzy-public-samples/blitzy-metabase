/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * User-specified rules: `review_rules` reports "No user rules provided." — that single line is the
 * whole document, so no project rule governs this file and nothing below is written on a rule's
 * behalf. The binding constraints are the plan's, and three of them shape every line here:
 *
 *  - NO SCHEMA AUTHORITY. These objects MIRROR the Liquibase-managed schema and never author it.
 *    There is no schema-utility reference anywhere in this file, no index or constraint object, and
 *    no primary-key declaration — see the note on [BookmarkTable] for why the last of those is a
 *    deliberate omission rather than an oversight.
 *  - ONE SEAM. This file names no retained-runtime type and no non-SPI facade type, in code or in a
 *    string literal. It needs Exposed, `java.time` and this package's own dialect strategy, and
 *    nothing else.
 *  - TOTAL, SIDE-EFFECT-FREE INITIALIZATION. Declaring a table opens no connection and reads no
 *    metadata, so these objects load in a JVM with no JDBC driver in reach. That is what keeps
 *    module initialization total, and it is why `created_at` resolves its engine at read and write
 *    time instead of at declaration time.
 *
 * Fidelity here is semantic, never textual: what is preserved is the rows, columns, order and
 * parameter binding the retained implementation produces on each of the three supported
 * application databases, not the SQL text — two independent generators do not emit identical text,
 * and the retained application already varies its own identifier quoting per engine
 * (`src/metabase/app_db/connection.clj:101-109`).
 */
package metabase.bookmarks.db

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.Table
import java.time.Instant
import java.time.OffsetDateTime

/*
 * =====================================================================================
 * Why every identifier in this module comes from this one file
 * =====================================================================================
 *
 * `BookmarkRepository`, `BookmarkOrderingRepository` and `BookmarksUnionQuery` own every SQL
 * statement the module issues, and each of them must express itself with the objects declared
 * here — never with a hand-written table or column name. The reason is mechanical rather than
 * stylistic: the three supported engines disagree about identifier case and quoting. The
 * application database's schema is created with Liquibase's `QUOTE_ALL_OBJECTS` strategy
 * (`resources/liquibase.yaml:47`), so H2 holds these names quoted and upper-cased while
 * PostgreSQL holds them lower-cased, which is exactly why the retained implementation selects a
 * quoting style per engine (`src/metabase/app_db/connection.clj:101-109`). Exposed resolves the
 * same question from JDBC metadata — its identifier manager applies the engine's case rule and
 * then quotes only what needs quoting — but it can only do so for a name it owns as a `Column` or
 * a `Table`. A string literal spliced into a query bypasses all of that and works on whichever
 * engine the author happened to try.
 *
 * Names are therefore declared here exactly once, in the physical lower-case form the DDL uses,
 * with no schema qualifier: `public.` or `PUBLIC.` would be wrong on at least one engine and
 * Exposed supplies neither.
 *
 * =====================================================================================
 * The seven unique constraints — documented, never declared
 * =====================================================================================
 *
 * The plan's no-schema-authority rule makes an index or constraint object in an Exposed `Table` a
 * liability: Exposed treats those declarations as DDL it may create, and nothing in this module
 * needs their metadata. They are recorded here instead, with their sources, because three sibling
 * files depend on knowing them:
 *
 *  1. `unique_card_bookmark_user_id_card_id (user_id, card_id)`
 *     — `resources/migrations/initialization/metabase_postgres.sql:2430-2434`
 *  2. `unique_collection_bookmark_user_id_collection_id (user_id, collection_id)`
 *     — `resources/migrations/initialization/metabase_postgres.sql:2446-2450`
 *  3. `unique_dashboard_bookmark_user_id_dashboard_id (user_id, dashboard_id)`
 *     — `resources/migrations/initialization/metabase_postgres.sql:2462-2466`
 *  4. `idx_document_bookmark_user_document_unique (user_id, document_id)`
 *     — `resources/migrations/057_update_migrations.yaml:407-415`
 *  5. `idx_exploration_bookmark_user_exploration_unique (user_id, exploration_id)`
 *     — `resources/migrations/064/20260519_exploration_bookmark.yaml:97-105`
 *  6. `unique_bookmark_user_id_type_item_id (user_id, type, item_id)`
 *     — `resources/migrations/initialization/metabase_postgres.sql:2422-2426`
 *  7. `unique_bookmark_user_id_ordering (user_id, ordering)`
 *     — `resources/migrations/initialization/metabase_postgres.sql:2414-2418`
 *
 * Constraints 1 to 5 are why the create path's pre-insert existence check is meaningful for all
 * five targets rather than three: the check exists to turn a constraint violation into the
 * baseline's `400 Bookmark already exists`, and every one of the five tables carries the
 * constraint that would otherwise fire (`src/metabase/bookmarks/api.clj:55-57`). Constraint 7 is
 * why the ordering replacement deletes every row for the user and then inserts the new sequence
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`): a row-by-row update, or an upsert, would
 * transiently place two rows at one `(user_id, ordering)` pair and fail.
 *
 * =====================================================================================
 * `archived` is NOT NULL, and the list query still tests `IS NULL`
 * =====================================================================================
 *
 * Every physical `archived` column is `NOT NULL`, on all three engines, and is declared that way
 * below because this file is a mirror. Yet the list query's five predicates each read
 * `(archived = false OR archived IS NULL)` (`src/metabase/bookmarks/models/bookmark.clj:163-166`),
 * and the `IS NULL` arm is load-bearing rather than defensive: the value arrives through a LEFT
 * JOIN that misses for four of the five item types on any given row, so a card bookmark's
 * `dashboard.archived` is genuinely NULL. Marking the columns `.nullable()` to make that read
 * convenient would misstate the schema, so they are not marked; the query file reads a possibly
 * absent value with Exposed's `ResultRow.getOrNull`, which returns `null` instead of raising for a
 * column the join did not supply. The same applies to every projected column, not only `archived`
 * — see the test fixture at `test/metabase/bookmarks/models/bookmark_test.clj:13-26`, where a
 * dashboard bookmark's card and collection projections are all null.
 */

/**
 * `character varying(16)` — the width of `report_card.type`, the only column of that width any of
 * these mirrors reads (`resources/migrations/001_update_migrations.yaml:5375-5388`).
 *
 * The three width constants here exist so that a declared width is written once and read at every
 * use site by the same name. Each is named after the DDL declaration rather than after a domain
 * concept on purpose: the number is not a policy this module gets to choose, it is a fact about a
 * column that another module owns, so a name like `CARD_TYPE_LENGTH` would suggest a decision was
 * made here. The column each width belongs to is cited at its own declaration below.
 */
private const val VARCHAR_16: Int = 16

/**
 * `character varying(254)` — the width of `report_card.name`, `report_card.display` and
 * `report_dashboard.name` (`resources/migrations/initialization/metabase_postgres.sql:1359,1361,1434`).
 */
private const val VARCHAR_254: Int = 254

/**
 * `character varying(255)` — the width of `bookmark_ordering.type` and
 * `collection.authority_level` (`resources/migrations/initialization/metabase_postgres.sql:74,159`).
 */
private const val VARCHAR_255: Int = 255

/**
 * The four columns every bookmark table has, and the vocabulary that makes the five of them
 * interchangeable.
 *
 * ## Why a shared base rather than five independent declarations
 *
 * The retained implementation is itself parameterised over the item column: its lookup map binds
 * each model string to a bookmark model and an item-id key, and the create, duplicate-check and
 * delete paths then use that key uniformly (`src/metabase/bookmarks/api.clj:25-31,53-74`). Five
 * unrelated `Table` objects would force the ported repository into a five-way branch that the
 * original does not have, which is a structural difference and therefore a place for the five
 * paths to drift apart. [itemId] is that key: on [CardBookmarkTable] it *is* the physical
 * `card_id` column, on [DashboardBookmarkTable] it is `dashboard_id`, and so on, so one statement
 * expresses all five faithfully.
 *
 * The class is `sealed` because the set is closed by the schema, not by preference: these are the
 * five bookmark tables the application database has (`src/metabase/bookmarks/models/bookmark.clj:13-18`
 * registers exactly six bookmark-owned tables, of which `bookmark_ordering` is not one of these
 * five — see [BookmarkOrderingTable]). Sealing also gives a caller exhaustiveness when it branches
 * on a table, with no default arm to hide a sixth case that should have been handled.
 *
 * ## No primary key is declared, deliberately
 *
 * Exposed uses a `primaryKey` declaration for exactly two things: rendering DDL, and choosing the
 * conflict target of an upsert. This module does neither — it never creates a table, and the
 * ordering replacement is a delete followed by an insert precisely because an upsert cannot honour
 * constraint 7 above. Declaring one would add a schema statement this file has no authority to
 * make, for no consumer. The one piece of key metadata the module *does* need is the generated
 * key: Exposed derives that from the column marked auto-incrementing rather than from the primary
 * key, so [id] below supplies it. The physical primary key exists in the schema either way —
 * `resources/migrations/initialization/metabase_postgres.sql:110-117` attaches an identity
 * sequence to `card_bookmark.id`, `metabase_mysql.sql:68-79` declares `AUTO_INCREMENT` with
 * `PRIMARY KEY`, and `metabase_h2.sql:644-650` declares an identity column and a named primary-key
 * constraint. This file simply does not restate it.
 *
 * @param tableName the physical table name, stated explicitly so nothing depends on Exposed's
 *   class-name-derived default.
 * @param itemIdColumnName the physical name of this table's item-id column.
 * @param discriminator the value this table's rows carry in the list query's `type` column and in
 *   `bookmark_ordering.type`. Ported from the lookup map's keys
 *   (`src/metabase/bookmarks/api.clj:27-31`) and from the literals the union branches project
 *   (`src/metabase/bookmarks/models/bookmark.clj:81,91,101,111,122`). It lives here so that the
 *   projected literal, the three-way ordering join and any ordering row written for this table all
 *   read the same value from one place; a per-file literal would let those three drift.
 */
public sealed class BookmarkTable(
    tableName: String,
    itemIdColumnName: String,
    public val discriminator: String,
) : Table(tableName) {

    /**
     * Surrogate key, auto-incrementing on every engine.
     *
     * Declared `integer().autoIncrement()`, which is engine-neutral by construction, and never
     * predicted client-side: the value is always read back from the database. The three engines
     * spell the mechanism three ways — an identity sequence on PostgreSQL
     * (`resources/migrations/initialization/metabase_postgres.sql:110-117`), `int NOT NULL
     * AUTO_INCREMENT` on MySQL and MariaDB (`metabase_mysql.sql:69`), and `INTEGER GENERATED BY
     * DEFAULT AS IDENTITY(START WITH 1)` on H2 (`metabase_h2.sql:645`) — and none of the three is
     * readable from the insert statement, because `RETURNING` is unavailable on MySQL. The create
     * path therefore inserts, takes the generated key, and re-reads the persisted row by it.
     *
     * Marking the column auto-incrementing is what makes that key available: Exposed's
     * `Table.autoIncColumn` is the first column whose type reports itself auto-incrementing, and
     * it is what an insert consults when it maps generated keys back onto columns.
     */
    public val id: Column<Int> = integer("id").autoIncrement()

    /**
     * Owning user. `integer NOT NULL` on every engine, with a cascading foreign key to the user
     * table that this file does not restate — `resources/migrations/initialization/metabase_mysql.sql:78`
     * declares it inline, `metabase_h2.sql:996` and `metabase_postgres.sql:3306-3310` as separate
     * statements.
     *
     * Every statement the module issues against a bookmark table is scoped by this column: the
     * union branches filter on it (`src/metabase/bookmarks/models/bookmark.clj:84,94,104,114,125`),
     * the duplicate check and the delete both include it
     * (`src/metabase/bookmarks/api.clj:55-57,71-73`), and it is one of the two values the insert
     * payload carries (`src/metabase/bookmarks/api.clj:58`).
     */
    public val userId: Column<Int> = integer("user_id")

    /**
     * The bookmarked item, under this table's own physical column name.
     *
     * `integer NOT NULL` on every engine. There is deliberately no second accessor bearing the
     * physical name — `itemId` on [CardBookmarkTable] renders `card_id`, and a `cardId` alias
     * beside it would read like a second column. Use `itemId.name` where the physical name itself
     * is wanted.
     *
     * Note that the retained implementation projects this column twice in each union branch: once
     * under its own name, so the outer query's item joins have something to match on, and once
     * aliased to `item_id`, which is what the response carries
     * (`src/metabase/bookmarks/models/bookmark.clj:75-82`).
     */
    public val itemId: Column<Int> = integer(itemIdColumnName)

    /**
     * Creation timestamp, the list query's secondary sort key and a field of the create response.
     *
     * Registered through this package's dialect-aware mapping rather than one of Exposed's own
     * timestamp types, because the column is not one shape: `resources/liquibase.yaml:2-9` defines
     * `${timestamp_type}` as `timestamp with time zone` for PostgreSQL and H2 but `timestamp(6)`
     * for MySQL and MariaDB. That one Liquibase property governs all five of these tables
     * uniformly, so there is one `created_at` rule here and not two — the four tables declared in
     * the initialization scripts and the two declared by later migrations
     * (`resources/migrations/057_update_migrations.yaml:347-355`,
     * `resources/migrations/064/20260519_exploration_bookmark.yaml:39-45`) all follow it. The three
     * physical renderings, for the record:
     *
     *  - PostgreSQL — `created_at timestamp with time zone DEFAULT now() NOT NULL`
     *    (`resources/migrations/initialization/metabase_postgres.sql:98-103`)
     *  - MySQL and MariaDB — `created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)`, with
     *    no zone at all (`resources/migrations/initialization/metabase_mysql.sql:68-79`)
     *  - H2 — `"CREATED_AT" TIMESTAMP WITH TIME ZONE DEFAULT LOCALTIMESTAMP ... NOT NULL`
     *    (`resources/migrations/initialization/metabase_h2.sql:644-649`)
     *
     * H2's default expression is a third lexical rendering of PostgreSQL's `now()`, which the
     * differential suite captures per engine rather than assuming. Nothing here depends on the
     * default expression: the value is a database default on all three engines and the create path
     * does not supply it (`src/metabase/bookmarks/api.clj:58`).
     *
     * The engine question is answered at read and write time, inside the transaction doing the
     * work, never at declaration time. That is not a preference: these objects are class-
     * initialised before any engine is known — the route the module is mounted on is reached from
     * an unconditional top-level definition evaluated during the release ahead-of-time sweep — and
     * one Spring context has to stay correct across all three engines as the test harness rebinds
     * the application database after boot. A type that probed the database when the object loaded
     * would break the first requirement and silently freeze the first engine it saw, violating the
     * second.
     */
    public val createdAt: Column<Instant> = bookmarkCreatedAt()

    /**
     * The same physical [createdAt] column, read with the offset the driver reported.
     *
     * ## Why two readings of one column
     *
     * The two readers of `created_at` need different things from it, and neither need is negotiable.
     *
     * The list query projects it only so that `ORDER BY … created_at DESC`
     * (`src/metabase/bookmarks/models/bookmark.clj:172-177`) has a column to sort on, and the engine
     * does the sorting; the value itself is dropped before the response, because
     * `normalize-bookmark-result` keeps only the keys of the closed `BookmarkResult` map
     * (`src/metabase/bookmarks/models/bookmark.clj:31-44`, `:68-70`). A canonical instant is exactly
     * right there, and [createdAt] is that.
     *
     * The create endpoint returns the raw inserted row (`src/metabase/bookmarks/api.clj:58`), whose
     * `created_at` the retained JSON encoder renders from the driver's own `java.time` value
     * (`src/metabase/server/middleware/json.clj:26`). On H2 that value carries the offset in force
     * when the column's `LOCALTIMESTAMP` default fired, and the retained response renders that
     * offset verbatim — so an instant, which has no offset, cannot reproduce it. This expression is
     * the mapping that can.
     *
     * ## Not a second column
     *
     * This is an expression over [createdAt], not a second registered column: two columns of the
     * same name on one `Table` would both appear in `selectAll()` and in every generated `INSERT`.
     * It renders exactly what [createdAt] renders, so it is the same column to the engine.
     *
     * Because Exposed compares expressions by their rendered SQL, this expression and [createdAt]
     * are indistinguishable as result-row keys — a select list must contain one or the other, never
     * both. `BookmarkRepository.create` projects this one explicitly for that reason; see
     * [metabase.bookmarks.db.BookmarkCreatedAtWithOffset].
     */
    public val createdAtWithOffset: ExpressionWithColumnType<OffsetDateTime> =
        createdAt.preservingDriverOffset()
}

/**
 * `card_bookmark` — one row per (user, card) pair.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:98-103` (identity sequence at
 * `:110-117`), `metabase_mysql.sql:68-79`, `metabase_h2.sql:644-649`. Unique constraint 1 in the
 * file header.
 */
public object CardBookmarkTable : BookmarkTable("card_bookmark", "card_id", "card")

/**
 * `dashboard_bookmark` — one row per (user, dashboard) pair.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:349-354`,
 * `metabase_mysql.sql:227-238`, `metabase_h2.sql:107-112`. Unique constraint 3 in the file header.
 *
 * This is the one bookmark type whose collection is inherited rather than owned: the list query's
 * collection join reaches it through `report_dashboard.collection_id`, which is why
 * [ReportDashboardProjection] declares that column even though nothing projects it.
 */
public object DashboardBookmarkTable : BookmarkTable("dashboard_bookmark", "dashboard_id", "dashboard")

/**
 * `collection_bookmark` — one row per (user, collection) pair.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:168-173`,
 * `metabase_mysql.sql:122-133`, `metabase_h2.sql:836-841`. Unique constraint 2 in the file header.
 *
 * The only target whose create path carries an extra step. The retained model runs an enterprise
 * content check before inserting a row here
 * (`src/metabase/bookmarks/models/bookmark.clj:189-195`), which the port invokes explicitly
 * because Exposed has no equivalent lifecycle hook. That check is a facade concern and appears
 * nowhere in this file.
 */
public object CollectionBookmarkTable : BookmarkTable("collection_bookmark", "collection_id", "collection")

/**
 * `document_bookmark` — one row per (user, document) pair.
 *
 * Created by migration rather than by the initialization scripts, so it has one source for all
 * three engines: `resources/migrations/057_update_migrations.yaml:319-355` (the `createTable` at
 * `:324`, `tableName` at `:325`). Its columns are `id int autoIncrement` (`:328-335`),
 * `user_id int NOT NULL` (`:336-341`), `document_id int NOT NULL` (`:342-347`) and
 * `created_at ${timestamp_type}` with `defaultValueComputed: current_timestamp`, `NOT NULL`
 * (`:348-355`) — the same shape as the four older tables, and the same `created_at` rule. Unique
 * constraint 4 in the file header.
 */
public object DocumentBookmarkTable : BookmarkTable("document_bookmark", "document_id", "document")

/**
 * `exploration_bookmark` — one row per (user, exploration) pair.
 *
 * Also migration-only: `resources/migrations/064/20260519_exploration_bookmark.yaml:15-45`, with
 * `id` at `:19-26`, `user_id` at `:27-32`, `exploration_id` at `:33-38` and `created_at` at
 * `:39-45`. Unique constraint 5 in the file header.
 *
 * This is the fifth bookmark type, and the one the port cannot omit without failing REST parity:
 * the runtime's model enum has five members (`src/metabase/bookmarks/api.clj:14-17`), so dropping
 * it would turn a working request into a validation error.
 */
public object ExplorationBookmarkTable : BookmarkTable("exploration_bookmark", "exploration_id", "exploration")

/**
 * The five bookmark tables in the order the retained implementation's `UNION ALL` branches them.
 *
 * The order is load-bearing rather than cosmetic. Each branch projects the same eight columns with
 * four of the five item-id columns NULL-padded, and the branch order fixes which position each
 * table's real column occupies (`src/metabase/bookmarks/models/bookmark.clj:75-125`: card,
 * dashboard, collection, document, then exploration). A union built from this list in this order
 * reproduces that layout without restating it five times.
 *
 * Declared at file scope rather than as a companion of [BookmarkTable] on purpose. A companion
 * would be constructed by the sealed class's own static initializer, which would then have to
 * initialize the five objects while their construction is calling back into the base class — a
 * cycle that is harmless on one thread and a class-initialization deadlock on two. At file scope
 * the dependency runs one way: this list touches the five objects, and none of them touches the
 * list.
 */
public val BOOKMARK_TABLES: List<BookmarkTable> = listOf(
    CardBookmarkTable,
    DashboardBookmarkTable,
    CollectionBookmarkTable,
    DocumentBookmarkTable,
    ExplorationBookmarkTable,
)

/**
 * `bookmark_ordering` — the user's explicit ordering of their bookmarks.
 *
 * The sixth bookmark-owned table (`src/metabase/bookmarks/models/bookmark.clj:16`), and the odd one
 * out in three ways. It is not a [BookmarkTable]: it has **no `created_at` column**, its item
 * reference is a loose `(type, item_id)` pair rather than a typed foreign key, and it is the only
 * bookmark-owned table that the list query reads through a join instead of a union branch.
 *
 * DDL, identical in shape on all three engines:
 *  - `resources/migrations/initialization/metabase_postgres.sql:71-77`, with the identity sequence
 *    at `:84-91`
 *  - `resources/migrations/initialization/metabase_mysql.sql:52-63`
 *  - `resources/migrations/initialization/metabase_h2.sql:283-289`
 *
 * It carries both of the two-column unique constraints in the file header — number 6 on
 * `(user_id, type, item_id)`, which is what makes one ordering row per bookmark, and number 7 on
 * `(user_id, ordering)`, which is what forces the replacement to be a delete followed by an insert.
 *
 * Two statements touch it. The list query left-joins it on all three of `user_id`, `type` and
 * `item_id` and orders by [ordering] (`src/metabase/bookmarks/models/bookmark.clj:157-160,172-177`);
 * the ordering endpoint deletes every row for the user and inserts the supplied sequence with a
 * zero-based `ordering` (`:180-187`). The two write statements commit separately, matching the
 * retained implementation, which issues them with no surrounding transaction.
 */
public object BookmarkOrderingTable : Table("bookmark_ordering") {

    /**
     * Surrogate key. Auto-incrementing on every engine, exactly as on the five bookmark tables —
     * an identity sequence on PostgreSQL
     * (`resources/migrations/initialization/metabase_postgres.sql:84-91`), `AUTO_INCREMENT` on
     * MySQL (`metabase_mysql.sql:53`), an identity column on H2 (`metabase_h2.sql:284`).
     *
     * Never read and never written by this module: the replacement inserts rows without it and
     * deletes by `user_id`. It is declared because it exists, and because omitting a column from a
     * mirror is how a mirror stops being one.
     */
    public val id: Column<Int> = integer("id").autoIncrement()

    /**
     * Owning user. `integer NOT NULL`. Both write statements and the list query's join predicate
     * are scoped by it (`src/metabase/bookmarks/models/bookmark.clj:158,184,187`).
     */
    public val userId: Column<Int> = integer("user_id")

    /**
     * Bookmark type — the same discriminator [BookmarkTable.discriminator] carries.
     *
     * `character varying(255) NOT NULL` on PostgreSQL
     * (`resources/migrations/initialization/metabase_postgres.sql:74`), `varchar(255) COLLATE
     * utf8mb4_unicode_ci NOT NULL` on MySQL (`metabase_mysql.sql:55`), `CHARACTER VARYING(255) NOT
     * NULL` on H2 (`metabase_h2.sql:286`). MySQL's collation is a property of the stored column
     * rather than of a query against it, and this file authors no DDL, so no collation is declared
     * here; passing one would only ever appear in a `CREATE TABLE` this module never emits.
     */
    public val type: Column<String> = varchar("type", VARCHAR_255)

    /**
     * The ordered item's id, matched against the union's `item_id`
     * (`src/metabase/bookmarks/models/bookmark.clj:160`).
     *
     * `integer NOT NULL`, and deliberately not a foreign key: one column addresses rows in five
     * different item tables, so there is nothing single for it to reference. The MySQL dump says so
     * outright in the column comment — the item "may no longer exist"
     * (`resources/migrations/initialization/metabase_mysql.sql:56`). A stale ordering row is
     * therefore normal, and it is harmless: the join simply matches nothing.
     */
    public val itemId: Column<Int> = integer("item_id")

    /**
     * Zero-based position within the user's ordering, and the list query's primary sort key.
     *
     * `integer NOT NULL` (`resources/migrations/initialization/metabase_postgres.sql:76`). The
     * values are assigned by position when the ordering is replaced, starting at zero
     * (`src/metabase/bookmarks/models/bookmark.clj:185-187`).
     *
     * Bookmarks with no ordering row sort by the NULL this column's absent join produces, and where
     * that NULL lands differs by engine — which is why the sort direction is a dialect decision
     * ([Dialect.orderingSortOrder]) rather than a constant.
     */
    public val ordering: Column<Int> = integer("ordering")
}

/*
 * =====================================================================================
 * The five read-only projections
 * =====================================================================================
 *
 * Everything below mirrors a table this module does not own. The list query left-joins all five to
 * resolve a bookmark's display fields and to filter archived items
 * (`src/metabase/bookmarks/models/bookmark.clj:131-166`), and the module issues no INSERT, UPDATE
 * or DELETE against any of them — nor could it legitimately: the plan places the whole of
 * `src/metabase/queries`, `src/metabase/dashboards`, `src/metabase/collections`,
 * `src/metabase/documents` and `src/metabase/explorations` out of scope, so these tables belong to
 * modules this pilot must leave untouched. They are observers, and the `Projection` suffix is there
 * to make that visible at every use site.
 *
 * Each carries only the columns the ported statements actually need, plus the small number the
 * schema mirror would be misleading without. Two consequences of the DDL are worth stating once,
 * because they apply to all five:
 *
 *  - `archived` is `boolean` on PostgreSQL and H2 but `bit(1)` on MySQL and MariaDB, because
 *    `resources/liquibase.yaml:36-44` defines `${boolean.type}` that way — corroborated by
 *    `resources/migrations/initialization/metabase_mysql.sql:104` and `:989` against
 *    `metabase_postgres.sql:1368` and `metabase_h2.sql:482`. Exposed's boolean column type is used
 *    on all three. Its conversion accepts a `Boolean`, any `Number` compared against zero, or a
 *    string, which covers what the MariaDB driver returns for a `BIT(1)`; a driver that instead
 *    handed back a raw bit as a byte array would not be covered. That residual risk is recorded
 *    rather than guessed at: the golden-dataset comparison running on MySQL is what settles it,
 *    since all five archived predicates depend on the answer, and if a custom mapping turns out to
 *    be needed the branch belongs in this package's dialect strategy and not here.
 *  - Character columns declared `${text.type}` are `text` on PostgreSQL, `longtext` on MySQL and
 *    `CHARACTER LARGE OBJECT` on H2 (`resources/liquibase.yaml:19-26`). H2's is a CLOB, and a JDBC
 *    driver may hand back a lazy handle whose content is only readable while its row is current.
 *    Those columns are therefore declared with eager loading, which converts the value as the row
 *    is read instead of when it is later consumed. Columns the DDL declares as `varchar` are
 *    declared as `varchar` with their real length, so the mirror stays exact.
 */

/**
 * `report_card` — the physical table behind a card bookmark.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:1355-1382`,
 * `metabase_mysql.sql:976-1017`, `metabase_h2.sql:469-496`, with `type` added later by
 * `resources/migrations/001_update_migrations.yaml:5375-5388`.
 *
 * The list query joins it on `bookmark.card_id = card.id`
 * (`src/metabase/bookmarks/models/bookmark.clj:152`) and projects five of its columns
 * (`:134-138`).
 */
public object ReportCardProjection : Table("report_card") {

    /**
     * Join target of the card branch (`src/metabase/bookmarks/models/bookmark.clj:152`).
     * `integer NOT NULL` at `resources/migrations/initialization/metabase_postgres.sql:1356`.
     */
    public val id: Column<Int> = integer("id")

    /**
     * Card name. `character varying(254) NOT NULL` on PostgreSQL
     * (`resources/migrations/initialization/metabase_postgres.sql:1359`), the same on MySQL
     * (`metabase_mysql.sql:980`) and H2 (`metabase_h2.sql:473`).
     */
    public val name: Column<String> = varchar("name", VARCHAR_254)

    /**
     * Optional description. `text` and nullable
     * (`resources/migrations/initialization/metabase_postgres.sql:1360`; `longtext` at
     * `metabase_mysql.sql:981`, `CHARACTER LARGE OBJECT` at `metabase_h2.sql:474`).
     *
     * The response omits it when null, which is what the retained normalization does by dropping
     * every nil-valued key (`src/metabase/bookmarks/models/bookmark.clj:50`).
     */
    public val description: Column<String?> = text("description", eagerLoading = true).nullable()

    /**
     * Visualization display type. `character varying(254) NOT NULL`
     * (`resources/migrations/initialization/metabase_postgres.sql:1361`).
     */
    public val display: Column<String> = varchar("display", VARCHAR_254)

    /**
     * Card kind — `question`, `model` or `metric`.
     *
     * `varchar(16) NOT NULL` with a database default of `question`, added by
     * `resources/migrations/001_update_migrations.yaml:5375-5388` and therefore absent from all
     * three initialization scripts.
     *
     * This is the one projected column whose response name differs from its physical name: the list
     * query aliases it to the card model's qualified `card_type`
     * (`src/metabase/bookmarks/models/bookmark.clj:135`), and the model test's hand-built fixture
     * row confirms that alias independently
     * (`test/metabase/bookmarks/models/bookmark_test.clj:24`). That fixture carries a null for it,
     * which is the LEFT-JOIN-missed case and not a nullable column — the column itself is
     * `NOT NULL`, and it is declared that way here.
     */
    public val type: Column<String> = varchar("type", VARCHAR_16)

    /**
     * Archive flag. `boolean DEFAULT false NOT NULL`
     * (`resources/migrations/initialization/metabase_postgres.sql:1368`; `bit(1)` at
     * `metabase_mysql.sql:989`, `BOOLEAN` at `metabase_h2.sql:482`).
     *
     * One of the five columns the list query's WHERE clause tests as
     * `(archived = false OR archived IS NULL)`
     * (`src/metabase/bookmarks/models/bookmark.clj:163-166`). See the file header for why the
     * `IS NULL` arm is required even though the column is `NOT NULL`.
     */
    public val archived: Column<Boolean> = bool("archived")

    /**
     * Owning collection, `integer` and nullable — null means the root collection
     * (`resources/migrations/initialization/metabase_postgres.sql:1369`).
     *
     * Part of the mirror rather than of a statement: the ported list query never projects or
     * predicates it, and the collection join reaches a card's collection through the bookmark's own
     * `collection_id` or the dashboard's, never through this column
     * (`src/metabase/bookmarks/models/bookmark.clj:155-156`). It is declared so that this file
     * describes the same six columns of `report_card` that the port's schema review covers, and so
     * that a reader checking the mirror against the DDL finds the nullable card-to-collection
     * relationship where they expect it. Contrast [ReportDashboardProjection.collectionId], which
     * is genuinely read.
     */
    public val collectionId: Column<Int?> = integer("collection_id").nullable()
}

/**
 * `report_dashboard` — the physical table behind a dashboard bookmark.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:1430-1451`,
 * `metabase_mysql.sql:1039-1071`, `metabase_h2.sql:672-693`.
 *
 * Joined on `bookmark.dashboard_id = dashboard.id`
 * (`src/metabase/bookmarks/models/bookmark.clj:153`), with three columns projected (`:139-141`)
 * and a fourth read only by the collection join.
 */
public object ReportDashboardProjection : Table("report_dashboard") {

    /** Join target of the dashboard branch. `integer NOT NULL` at `metabase_postgres.sql:1431`. */
    public val id: Column<Int> = integer("id")

    /**
     * Dashboard name. `character varying(254) NOT NULL`
     * (`resources/migrations/initialization/metabase_postgres.sql:1434`).
     */
    public val name: Column<String> = varchar("name", VARCHAR_254)

    /**
     * Optional description, `text` and nullable
     * (`resources/migrations/initialization/metabase_postgres.sql:1435`).
     */
    public val description: Column<String?> = text("description", eagerLoading = true).nullable()

    /**
     * Archive flag, `boolean DEFAULT false NOT NULL`
     * (`resources/migrations/initialization/metabase_postgres.sql:1445`). Second of the five
     * archived predicates.
     */
    public val archived: Column<Boolean> = bool("archived")

    /**
     * The dashboard's collection, `integer` and nullable
     * (`resources/migrations/initialization/metabase_postgres.sql:1447`).
     *
     * **Required, and never projected.** The list query's collection join is a disjunction rather
     * than an equality — `collection.id IN (bookmark.collection_id, dashboard.collection_id)`,
     * written with an explicit identifier to work around a generator limitation the source
     * attributes to a HoneySQL issue (`src/metabase/bookmarks/models/bookmark.clj:154-156`). That
     * second arm is what lets a *dashboard* bookmark inherit its dashboard's collection, so that
     * the collection's authority level and archived state apply to it. Omitting this column would
     * silently break the clause the plan singles out as the one most likely to be mis-ported: the
     * query would still run, and dashboard bookmarks would quietly lose their inherited collection.
     */
    public val collectionId: Column<Int?> = integer("collection_id").nullable()
}

/**
 * `collection` — the physical table behind a collection bookmark, and the table the disjunction
 * join resolves for dashboard bookmarks too.
 *
 * DDL: `resources/migrations/initialization/metabase_postgres.sql:149-161`,
 * `metabase_mysql.sql:99-117`, `metabase_h2.sql:307-319`, plus `is_remote_synced` from
 * `resources/migrations/058_update_migrations.yaml:911-925`.
 *
 * Five of its columns are projected (`src/metabase/bookmarks/models/bookmark.clj:142-146`) — more
 * than any other projection, and the reason the retained normalization has to drop the
 * collection-owned fields for any row that is not itself a collection bookmark, so they cannot
 * shadow the real item's name and description (`:50-62`).
 */
public object CollectionProjection : Table("collection") {

    /**
     * Join target of both arms of the disjunction
     * (`src/metabase/bookmarks/models/bookmark.clj:155-156`). `integer NOT NULL` at
     * `metabase_postgres.sql:150`.
     */
    public val id: Column<Int> = integer("id")

    /**
     * Collection name, mapped **nullable** — the one place in this file where the three engines
     * genuinely disagree about nullability rather than about a type name, and therefore the one
     * place where this projection differs from its two younger siblings on purpose.
     *
     * All three declarations, because the reconciliation is only checkable if all three are named:
     *
     *  - PostgreSQL: `name text NOT NULL`
     *    (`resources/migrations/initialization/metabase_postgres.sql:151`).
     *  - H2: `"NAME" CHARACTER LARGE OBJECT ... NOT NULL`
     *    (`resources/migrations/initialization/metabase_h2.sql:309`).
     *  - MySQL / MariaDB: `` `name` longtext COLLATE utf8mb4_unicode_ci `` — **no `NOT NULL`**
     *    (`resources/migrations/initialization/metabase_mysql.sql:101`).
     *
     * A mirror has to be readable against every engine it mirrors, and the widest of the three
     * declarations is the only mapping that is: non-nullable would raise on a MySQL row that
     * PostgreSQL could never have produced, turning a legitimate read into a deserialization
     * failure on one engine of the three the test matrix runs. The nullable mapping costs nothing
     * on the other two, where the schema guarantees a value, and nothing on the wire either — this
     * column is not projected by the POST read-back, and on the list path the retained
     * normalization drops the collection-owned fields for any row that is not itself a collection
     * bookmark (`src/metabase/bookmarks/models/bookmark.clj:50-62`), so a `null` reaches the
     * response only where the retained implementation would have carried one too.
     *
     * **Why the two siblings are non-nullable and this is not an inconsistency.**
     * [DocumentProjection.name] and [ExplorationProjection.name] are `Column<String>`, and that is
     * correct for them for a reason that does not apply here: both tables were created by
     * Liquibase rather than by the three hand-maintained initialization scripts, so a single
     * `nullable: false` in one changeset governs every engine at once —
     * `resources/migrations/057_update_migrations.yaml:145-150` for `document.name` and
     * `resources/migrations/064/20260428_explorations.yaml:21-26` for `exploration.name`. There is
     * no engine on which either can be null, so nothing is widened. `collection` predates that
     * mechanism, its three scripts diverged, and the divergence is what this mapping records. Read
     * as a triple — nullable here, non-nullable there — the three mappings are consistent with
     * each other precisely because each is the widest declaration of its own table.
     */
    public val name: Column<String?> = text("name", eagerLoading = true).nullable()

    /**
     * Optional description, `text` and nullable on every engine
     * (`resources/migrations/initialization/metabase_postgres.sql:152`).
     */
    public val description: Column<String?> = text("description", eagerLoading = true).nullable()

    /**
     * Archive flag, `boolean DEFAULT false NOT NULL`
     * (`resources/migrations/initialization/metabase_postgres.sql:154`; `bit(1)` at
     * `metabase_mysql.sql:104`, `BOOLEAN` at `metabase_h2.sql:312`). Third of the five archived
     * predicates, and the one that also hides a bookmark whose parent collection has been moved to
     * the trash.
     */
    public val archived: Column<Boolean> = bool("archived")

    /**
     * Authority level — `official`, or null for an ordinary collection.
     *
     * `character varying(255)` and nullable
     * (`resources/migrations/initialization/metabase_postgres.sql:159`;
     * `metabase_mysql.sql:109`, `metabase_h2.sql:317`). Projected, and omitted from the response
     * when null.
     */
    public val authorityLevel: Column<String?> = varchar("authority_level", VARCHAR_255).nullable()

    /**
     * Whether the collection is synced from a remote source.
     *
     * Added by `resources/migrations/058_update_migrations.yaml:911-925` as `${boolean.type}` with
     * `defaultValueBoolean: false` and — unlike every other boolean in this file —
     * `nullable: true`, so it is mapped nullable. It is the newest column any of these projections
     * reads, and it is projected (`src/metabase/bookmarks/models/bookmark.clj:144`), so its absence
     * would drop a field the response carries today.
     */
    public val isRemoteSynced: Column<Boolean?> = bool("is_remote_synced").nullable()
}

/**
 * `document` — the physical table behind a document bookmark.
 *
 * Migration-only, like `document_bookmark` itself: created by
 * `resources/migrations/057_update_migrations.yaml:128-228` (the `createTable` at `:133`,
 * `tableName` at `:134`), so there is one source for all three engines. Joined on
 * `bookmark.document_id = document.id`
 * (`src/metabase/bookmarks/models/bookmark.clj:161`), with two columns projected (`:147-148`) —
 * a document bookmark's response carries no description, because the query never asks for one.
 */
public object DocumentProjection : Table("document") {

    /**
     * Join target of the document branch. `int autoIncrement`, primary key, not nullable
     * (`resources/migrations/057_update_migrations.yaml:137-144`).
     */
    public val id: Column<Int> = integer("id")

    /**
     * Document name. `${text.type}` and `NOT NULL`
     * (`resources/migrations/057_update_migrations.yaml:145-150`), so `text` on PostgreSQL and H2
     * and `longtext` on MySQL.
     */
    public val name: Column<String> = text("name", eagerLoading = true)

    /**
     * Archive flag. `${boolean.type}` with `defaultValueBoolean: false` and `nullable: false`
     * (`resources/migrations/057_update_migrations.yaml:187-193`). Fourth of the five archived
     * predicates.
     */
    public val archived: Column<Boolean> = bool("archived")

    /**
     * Owning collection, `int` and nullable — null means the root collection
     * (`resources/migrations/057_update_migrations.yaml:181-186`).
     *
     * Declared for the same reason as [ReportCardProjection.collectionId] and read for no more:
     * the disjunction join reads only the bookmark's own `collection_id` and the dashboard's, so a
     * document bookmark resolves its collection through neither. Recorded here so the mirror of
     * this table matches the shape of the two older ones.
     */
    public val collectionId: Column<Int?> = integer("collection_id").nullable()
}

/**
 * `exploration` — the physical table behind an exploration bookmark, the fifth and newest
 * bookmarkable type.
 *
 * Migration-only: `resources/migrations/064/20260428_explorations.yaml:9-85` (the `createTable` at
 * `:9`, `tableName` at `:10`). Joined on `bookmark.exploration_id = exploration.id`
 * (`src/metabase/bookmarks/models/bookmark.clj:162`), with three columns projected (`:149-151`).
 */
public object ExplorationProjection : Table("exploration") {

    /**
     * Join target of the exploration branch. `int autoIncrement`, primary key, not nullable
     * (`resources/migrations/064/20260428_explorations.yaml:13-20`).
     */
    public val id: Column<Int> = integer("id")

    /**
     * Exploration name. `${text.type}` and `nullable: false`
     * (`resources/migrations/064/20260428_explorations.yaml:21-26`).
     */
    public val name: Column<String> = text("name", eagerLoading = true)

    /**
     * Optional description. `${text.type}` and `nullable: true`
     * (`resources/migrations/064/20260428_explorations.yaml:27-32`).
     */
    public val description: Column<String?> = text("description", eagerLoading = true).nullable()

    /**
     * Archive flag. `${boolean.type}` with `defaultValueBoolean: false` and `nullable: false`
     * (`resources/migrations/064/20260428_explorations.yaml:45-51`). Fifth of the five archived
     * predicates.
     */
    public val archived: Column<Boolean> = bool("archived")
}

