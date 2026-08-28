/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * The ordering-replacement repository: the port of `save-ordering!`
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`), which is the whole of what
 * `PUT /api/bookmark/ordering` writes.
 *
 * User-specified rules: `review_rules` reports "No user rules provided." — that single line is the
 * whole document, so no project rule governs this file and nothing below is written on a rule's
 * behalf. What governs it instead is the plan, and one of its decisions dominates every line here:
 *
 *   THE REPLACEMENT IS DELIBERATELY NON-ATOMIC. Two separately committed transactions, because
 *   that is what the retained implementation does. This is a fidelity pilot: the obviously
 *   "better" single-transaction implementation is the WRONG one here, and an earlier draft that
 *   proposed it was withdrawn. The full reasoning is on [BookmarkOrderingRepository.replaceOrdering]
 *   and it is written at length on purpose — a reader who arrives at
 *   `ExposedBookmarkOrderingRepository` and sees two `transaction { }` blocks will otherwise
 *   "fix" them into one and silently break the gate this pilot is measured by.
 *
 * Four further invariants shape the code:
 *
 *  - BOUNDED STATEMENT WORK. Two statements per replacement, whatever the length of the submitted
 *    list: one `DELETE` and one multi-row `INSERT … VALUES (…), (…), …`, which is the shape
 *    `t2/insert!` over a sequence emits. This is written with `JdbcTransaction.exec` rather than
 *    `Table.batchInsert` because Exposed 1.3.0's batch executable declares
 *    `isAlwaysBatch = true` and therefore executes once PER ROW — measured at 1,000 PostgreSQL
 *    `INSERT` executions for a 1,000-element ordering against the retained implementation's one.
 *    The rendering lives in the pure builder above `ExposedBookmarkOrderingRepository`, which is
 *    what makes the statement count assertable without a database.
 *  - ONE SEAM. This file names no retained-runtime type and no facade type at all — not even the
 *    module's authorization vocabulary, because replacing an ordering asks no authorization
 *    question. It needs Exposed, one Spring stereotype and this package's own table mirror, and
 *    nothing else. There is no such name in a string literal either, which is the one thing a
 *    bytecode check cannot see.
 *  - NO SCHEMA AUTHORITY. Every identifier comes from [BookmarkOrderingTable]; none is spliced
 *    into a string. No table is created, altered or truncated — see the note on `TRUNCATE` in
 *    [ExposedBookmarkOrderingRepository.replaceOrdering].
 *  - NO CACHED CONNECTION. Neither type here holds a `Connection`, a `DataSource` or an Exposed
 *    `Database`, in a field, a companion or a lazy delegate. Construction touches no database at
 *    all, which is what keeps module initialization total: the route expression that reaches this
 *    module is evaluated during the release ahead-of-time sweep, with no database in existence.
 *
 * Fidelity here is semantic, never textual (AAP §0.7.1): what is preserved is the rows, the
 * columns, the parameter binding and the transaction boundaries the retained implementation
 * produces on each of the three supported application databases — not the SQL text, which two
 * independent generators do not spell the same way.
 */
package metabase.bookmarks.db

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.stereotype.Repository

/**
 * One element of a submitted bookmark ordering: a bookmark type and the id of the item bookmarked.
 *
 * ## What it ports, and why it carries exactly two members
 *
 * `save-ordering!` projects each submitted element to **only** two keys before writing it
 * (`src/metabase/bookmarks/models/bookmark.clj:185-187`):
 *
 * ```
 * (map #(select-keys % [:type :item_id]))
 * ```
 *
 * So a client that sends a third field has it silently discarded today, and a third member here
 * would be a member with nowhere to go — the insert sets four columns, of which two are these and
 * two ([BookmarkOrderingTable.userId] and [BookmarkOrderingTable.ordering]) are supplied by the
 * repository rather than by the caller. The projection is reproduced *structurally*: this type
 * cannot carry a third value, so nothing has to remember to drop one.
 *
 * ## No position member — the list *is* the ordering
 *
 * There is deliberately no `ordering`, `index` or `position` member. `map-indexed` assigns the
 * `ordering` column from the element's **zero-based position in the received list** (`:187`), so
 * position is a property of the list and not of the element. A member here would be a second,
 * contradictable source of truth for it, and the first client to populate it and expect it to be
 * honoured would be right to be surprised. [BookmarkOrderingRepository.replaceOrdering] takes an
 * ordered `List` for exactly this reason.
 *
 * ## Types
 *
 * [type] is the **lowercase wire string**, never an upper-cased enum name — see the property. It
 * is a `String` rather than a module enum because this layer mirrors the physical
 * `character varying(255)` column, and because no enum exists in the ported module that this file
 * is permitted to reference: the interop layer's target vocabulary is upper-cased and belongs to
 * the authorization boundary, which the ordering path never consults.
 *
 * [itemId] is a `Long`, matching the module's other id signatures and the validated request body,
 * even though the column is a 32-bit `integer`. The narrowing is checked once, at the write site,
 * and never silent — [ExposedBookmarkOrderingRepository] documents exactly what happens to a value
 * that does not fit.
 *
 * Instances are immutable value objects with no behaviour, so they are safe to share across
 * threads; equality is structural, which is what lets a substituted test double assert on a
 * recorded list with a plain `assertEquals`.
 */
public data class BookmarkOrderingEntry(

    /**
     * The bookmark type, as the lowercase string the API and the database both use: `card`,
     * `dashboard`, `collection`, `document` or `exploration`.
     *
     * Ported from the `[:type Models]` entry of `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:19-23`, with `Models` at `:14-17`).
     *
     * ### Case is load-bearing, and a mismatch fails silently
     *
     * This value is written to `bookmark_ordering.type`, and the list query's ordering join
     * compares that column against the SQL string literals the five union branches project —
     * `'card'`, `'dashboard'`, `'collection'`, `'document'` and `'exploration'`, emitted lowercase
     * by `h2x/literal` (`src/metabase/bookmarks/models/bookmark.clj:81,91,101,111,122`) and matched
     * three ways on user, type and item at `:157-160`. An upper-cased or misspelled value would
     * **not** raise: the column takes any string of 255 characters, the join would simply match
     * nothing, and `GET /api/bookmark` would come back correctly populated but in the wrong order.
     * That is the failure mode the golden-dataset comparison exists to catch, and the reason the
     * canonical spelling lives in one place — [BookmarkTable.discriminator], which a caller can
     * read straight off the table object rather than retyping a literal.
     *
     * This layer deliberately does **not** validate the value against the five accepted strings.
     * The retained implementation does not either: `Models` is enforced by the request schema
     * before the handler body runs, and re-checking it here would either duplicate that contract
     * or, worse, disagree with it. A value that is not one of the five reaches the database and is
     * stored, exactly as it is today, where it joins to nothing.
     */
    public val type: String,

    /**
     * The bookmarked item's id — the `id` of a card, dashboard, collection, document or
     * exploration, according to [type].
     *
     * Ported from the `[:item_id ms/PositiveInt]` entry of `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:23`). Positivity is a request-schema concern and is not
     * re-checked here, for the same reason [type] is not: the retained implementation validates it
     * once, before the handler body runs.
     *
     * `Long` rather than `Int`, for consistency with the module's other id signatures and with the
     * validated request body that supplies it. The physical column is a 32-bit `integer`
     * (`resources/migrations/initialization/metabase_postgres.sql:75`), so a value outside that
     * range cannot be stored; what happens to one is documented on the write path rather than
     * pre-screened away here.
     *
     * There is no foreign key behind this column and none is implied. One column addresses rows in
     * five different item tables, so there is nothing single for it to reference, and the MySQL
     * dump says as much in the column comment — the item "may no longer exist"
     * (`resources/migrations/initialization/metabase_mysql.sql:56`). A stale ordering row is
     * therefore ordinary and harmless: the ordering join simply misses it.
     */
    public val itemId: Long,
)

/**
 * Every statement the module issues against `bookmark_ordering`.
 *
 * One operation, because the retained module has one: `save-ordering!`
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`), reached only from
 * `PUT /api/bookmark/ordering` (`src/metabase/bookmarks/api.clj:80-87`). The table's only other
 * reader is the list query, which joins it rather than calling anything here.
 *
 * ## Why this is an interface
 *
 * So that the module's unit tests run with **no database**. The module declares no JDBC driver, no
 * connection pool, no mocking library and no test harness — and cannot acquire one, because the
 * build forbids a project-level repository — so a collaborator that must be stood in for is stood
 * in for by a hand-written implementation of this interface. Every DB-touching verification of the
 * ordering path lives in the separate packaging-verification module, against the shaded artifact.
 *
 * That is only achievable if the interface stays free of persistence types, so it names no Exposed
 * type: no `Table`, no `Column`, no `Transaction`, no `ResultRow`, no `Database`, and neither a
 * `Connection` nor a `DataSource`. A fake is a few lines of plain Kotlin over a `MutableList`. The
 * interface also carries no annotation of any kind — the Spring stereotype belongs to the
 * implementation, so substituting one costs nothing and no test needs a container.
 *
 * ## The table, in one paragraph
 *
 * `bookmark_ordering` is the sixth bookmark-owned table
 * (`src/metabase/bookmarks/models/bookmark.clj:16`) and the odd one out: it is the **only one of
 * the six with no `created_at` column**, its item reference is a loose `(type, item_id)` pair
 * rather than a typed foreign key, and it is the only one the list query reads through a join
 * instead of a union branch. It is also never named in the request this pilot implements — yet it
 * is what this endpoint writes and what the list query's three-way ordering join reads
 * (`:157-160`), so omitting it was never an option.
 *
 * Two unique constraints govern what follows, and they are why the replacement has the shape it
 * has rather than a gentler one:
 *
 *  - `unique_bookmark_user_id_type_item_id (user_id, type, item_id)` —
 *    `resources/migrations/initialization/metabase_postgres.sql:2422-2426`, and identically on H2
 *    (`metabase_h2.sql:923`) and MySQL (`metabase_mysql.sql:59`). One ordering row per bookmark.
 *  - `unique_bookmark_user_id_ordering (user_id, ordering)` — `metabase_postgres.sql:2414-2418`,
 *    `metabase_h2.sql:922`, `metabase_mysql.sql:60`. One bookmark per position, which is what
 *    makes delete-then-insert the only available shape: no row-by-row update can permute a
 *    sequence without transiently placing two rows at one position.
 */
public interface BookmarkOrderingRepository {

    /**
     * Replaces the caller's entire bookmark ordering with [orderings].
     *
     * Ports `save-ordering!` (`src/metabase/bookmarks/models/bookmark.clj:180-187`) statement for
     * statement:
     *
     * ```
     * (defn save-ordering! [user-id orderings]
     *   (t2/delete! :model/BookmarkOrdering :user_id user-id)
     *   (t2/insert! :model/BookmarkOrdering (->> orderings
     *                                            (map #(select-keys % [:type :item_id]))
     *                                            (map-indexed #(assoc %2 :user_id user-id :ordering %1)))))
     * ```
     *
     * Four properties are read straight off those three lines and every one of them is part of the
     * contract:
     *
     *  1. **Two independent statements** — one `DELETE` and one multi-row `INSERT`, whatever the
     *     length of [orderings] — with no surrounding transaction. `t2/insert!` over a sequence
     *     emits a single `INSERT … VALUES (…), (…), …`, so the physical statement count the
     *     database sees does not grow with the submitted list, and neither does this
     *     implementation's. See the warning below for the transaction half of that sentence and
     *     [ExposedBookmarkOrderingRepository.replaceOrdering] for the one bound on the statement
     *     half — a placeholder budget, reached only far above any real ordering.
     *  2. **The delete is scoped by user alone.** Every ordering row belonging to [userId] is
     *     removed, whatever its type, so [orderings] is always a *total* ordering and never a
     *     partial update. There is no merge mode to add: the retained implementation has no such
     *     concept, and the docstring at `:181-182` says so outright — it "deletes all existing
     *     orderings for user so should be given a total ordering".
     *  3. **Position is the list index, zero-based, verbatim.** The element at index 0 is written
     *     with `ordering = 0`. The list is not sorted, not de-duplicated, not re-indexed around
     *     anything and not renumbered from one.
     *  4. **Each element contributes exactly its two values.** The row written sets four columns:
     *     the element's type and item id, [userId], and the index. Never `id` — that is a database
     *     default — and there is no `created_at` on this table to set.
     *
     * ## WARNING — this operation is deliberately NOT atomic. Do not "fix" it.
     *
     * The delete commits, and then the insert commits, in **two separate transactions**. That is
     * not an oversight and it is not a limitation of the implementation; it is the behaviour being
     * preserved. The retained implementation issues its two statements with no surrounding
     * transaction and nothing in the request path adds one, so:
     *
     *  - **A failed insert leaves the delete committed.** A caller whose insert violates a
     *    constraint is left with *no* ordering at all rather than with the ordering it had before.
     *    That happens today, and it happens here.
     *  - **Two concurrent requests for the same user can interleave.** The result is a partially
     *    replaced ordering, or a failure on `unique_bookmark_user_id_ordering`. Also true today.
     *
     * This is a fidelity pilot whose no-collateral-change gate turns on the two implementations
     * being *indistinguishable*, so the weakness is reproduced rather than repaired. An earlier
     * draft of the plan proposed wrapping the pair on the grounds that it is strictly better; that
     * reasoning was **withdrawn**, on three counts: a single transaction would not serialize
     * concurrent replacements anyway, "better" is not the same as "approved", and a behavioural
     * difference here is exactly what the differential suite is built to detect. Improving it is a
     * follow-on change with its own approval and its own concurrency tests, outside this pilot —
     * the decision is recorded in AAP §0.7.2 and repeated in §0.9.3, so it is a decision to be
     * revisited deliberately rather than a defect to be patched in passing.
     *
     * The same reasoning rules out every partial mitigation: no savepoint, no advisory or row lock,
     * no `SELECT … FOR UPDATE`, no retry, no upsert or `ON CONFLICT` / `ON DUPLICATE KEY`, and no
     * temporary-offset trick that renumbers through a range no live row occupies. Each of those
     * would change observable behaviour under concurrency, which is precisely what must not change.
     *
     * ## Errors propagate untranslated
     *
     * A constraint violation — most plausibly the same `(type, item_id)` pair appearing twice in
     * [orderings], which `unique_bookmark_user_id_type_item_id` rejects — surfaces as the driver's
     * own exception, uncaught and unwrapped. It is deliberately neither de-duplicated away nor
     * converted into a friendlier failure: the retained implementation surfaces it, the HTTP status
     * mapping is decided one layer up, and that mapping is built from responses the retained
     * implementation is *observed* to emit. Swallowing the error here would delete the very signal
     * the differential comparison reads.
     *
     * ## Empty list
     *
     * `[]` is valid input — the request schema is a `:sequential`
     * (`src/metabase/bookmarks/api.clj:19-23`), so it admits an empty one — and it means "I have no
     * ordering", which is a meaningful thing to say. The delete still runs; the insert is not
     * issued at all, matching Toucan's behaviour over an empty sequence. The endpoint answers
     * `204` either way.
     *
     * @param userId the id of the user whose ordering is being replaced. Supplied by the caller
     *   from the current-user identity resolved at the interop boundary; this layer neither
     *   resolves nor authorizes it, exactly as the retained function takes `user-id` as an
     *   argument. It scopes both statements, so it is the sole reason one user's ordering cannot
     *   touch another's.
     * @param orderings the desired ordering, in order, as a total replacement. An empty list is
     *   valid. The iteration order of this list is the stored order, so a caller must not pass a
     *   collection whose order is incidental.
     * @return the number of ordering rows written, which is `orderings.size` on success. Provided
     *   for observability and for tests; nothing observable depends on it, since the retained
     *   endpoint discards `save-ordering!`'s value and answers `204` with an empty body regardless.
     * @throws IllegalArgumentException if [userId], or any element's
     *   [BookmarkOrderingEntry.itemId], lies outside the range the 32-bit `integer` columns can
     *   store. See the implementation for why this is raised rather than truncated, and for **when**
     *   — the timing is part of this contract rather than an implementation detail, because it
     *   decides what the database holds afterwards. [userId] is narrowed *before* the delete, since
     *   the delete predicate needs it and the retained implementation's own delete would equally
     *   fail on an out-of-range `user_id` before writing anything. Every element's
     *   [BookmarkOrderingEntry.itemId] is narrowed *after* the delete has committed and before any
     *   insert is issued, which is what the retained statement pair does: `t2/delete!` and
     *   `t2/insert!` are two independent statements with no surrounding transaction
     *   (`src/metabase/bookmarks/models/bookmark.clj:180-187`), and `ms/PositiveInt` — `pos-int?` —
     *   admits a value far wider than the column, so the retained leg commits the delete and only
     *   then fails inside the driver. An over-wide item id therefore leaves the caller with **no**
     *   ordering rows on either implementation. AAP §0.7.2 is what requires that agreement.
     */
    public fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int
}

/*
 * =====================================================================================
 * The INSERT, built as a value: one statement per chunk, and no database in sight
 * =====================================================================================
 *
 * Everything between here and `ExposedBookmarkOrderingRepository` is a pure function over
 * values — no `Transaction`, no `Connection`, no dialect, no clock — which is what makes the
 * statement count assertable in `:bookmarks:test`, a source set with no JDBC driver on it and
 * no way to acquire one (`backend/bookmarks/build.gradle.kts` declares none and
 * `settings.gradle.kts` sets `FAIL_ON_PROJECT_REPOS`). The orchestrator below chunks, renders
 * and executes; the *shape* of what it executes is decided here and tested here.
 *
 * ## Why the statement is hand-rendered rather than left to `batchInsert`
 *
 * `Table.batchInsert` was the obvious expression of this insert and it was measurably the wrong
 * one. Exposed 1.3.0's `BatchInsertBlockingExecutable` sets `isAlwaysBatch = true`, so every
 * argument list it holds is executed separately — `addBatch()` per row and one *execution* per
 * row on the wire. Measured against the retained implementation on a 1,000-element ordering:
 * 1,000 PostgreSQL `INSERT` executions against 1, and 5,000 against 1 at the maximum practical
 * volume. JDBC batching masks most of the latency, but the physical work the database is asked
 * to do grew linearly with the submitted list while the retained implementation's did not, which
 * is a migration regression whatever the wall clock says.
 *
 * `t2/insert!` over a sequence emits ONE `INSERT INTO … VALUES (…), (…), …`
 * (`src/metabase/bookmarks/models/bookmark.clj:185-187`), so that is what is emitted here:
 * `JdbcTransaction.exec(sql, args, StatementType.INSERT)`, whose statement inherits
 * `BlockingExecutable.isAlwaysBatch = false` and therefore executes exactly once per call. It is
 * also Exposed's own idiom for engines that need it — `SQLServerBatchInsertStatement` renders a
 * multi-row `VALUES` list for precisely this reason.
 *
 * Nothing about that changes the transaction boundaries, and nothing about it changes the rows:
 * the same four columns, the same values, the same zero-based positions, the same parameter
 * binding, the same unique-constraint failures. Fidelity here is semantic (AAP §0.7.1), and a
 * multi-row `VALUES` list is the *retained* shape rather than a departure from it.
 */

/**
 * Renders the identifiers a statement names — nothing else.
 *
 * One collaborator, injected, for one reason: `Transaction.identity` needs a live transaction
 * (it reaches through `db.identifierManager` to apply the engine's own case and quoting rules),
 * and a statement builder that needed a live transaction could not be unit-tested at all. So the
 * builder asks *this* for every identifier it emits, the implementation the repository passes it
 * delegates to `identity`, and a test passes one that records what it was asked for.
 *
 * This is the only channel through which an identifier reaches the SQL. No table or column name
 * is ever spliced in as a literal: the schema is created with quoted identifiers, which H2 folds
 * to upper case and PostgreSQL to lower, so a hand-written name works on whichever engine its
 * author happened to try and fails on the others. Correspondingly, nothing here authors DDL or
 * invents a name — every identifier passed in comes off [BookmarkOrderingTable].
 *
 * Two of this table's four columns are SQL keywords, so the three engines really do disagree, and
 * the same table definitions render as (observed against each engine, with the module's own
 * `DatabaseConfig`):
 *
 * ```
 * H2          INSERT INTO BOOKMARK_ORDERING (USER_ID, "TYPE", ITEM_ID, "ORDERING") VALUES …
 * PostgreSQL  INSERT INTO bookmark_ordering (user_id, "type", item_id, "ordering") VALUES …
 * MySQL       INSERT INTO bookmark_ordering (user_id, `type`, item_id, `ordering`) VALUES …
 * ```
 *
 * That per-engine folding is `config/ExposedConfig.kt`'s `preserveKeywordCasing = false` doing its
 * work, and it applies to this statement for the same reason it applies to the DSL's: both reach
 * the engine's rules through the one `identity` call this interface wraps. A statement that
 * quoted a keyword column itself would freeze one engine's folding and fail on the other two.
 */
internal interface OrderingIdentifierQuoting {

    /** The quoted name of [table], as that engine spells it. */
    fun table(table: Table): String

    /**
     * The quoted, *unqualified* name of [column] — what an `INSERT` column list takes.
     * `Transaction.identity(Column)` is unqualified by design; `fullIdentity` is the qualified
     * form and would be a syntax error here.
     */
    fun column(column: Column<*>): String
}

/**
 * One row's worth of already-narrowed values: the three the caller supplies, per row.
 *
 * The fourth column the insert sets, `ordering`, is deliberately absent — it is the row's
 * zero-based position in the submitted list rather than a property of the row
 * (`src/metabase/bookmarks/models/bookmark.clj:187`, `map-indexed`), so it is supplied by the
 * renderer from the position it is walking and cannot be contradicted by a caller.
 *
 * `Int` throughout, because these values are on their way into three 32-bit `integer` columns
 * and the narrowing has already happened — see
 * [ExposedBookmarkOrderingRepository.replaceOrdering], which performs the item-id half of it after
 * the delete has committed and before any `INSERT` is issued. That ordering is deliberate: it is
 * what the retained statement pair does, so an unstorable id leaves the caller with no ordering
 * rows on either implementation, and no wrapped value can ever be stored.
 */
internal data class OrderingInsertRow(
    val userId: Int,
    val type: String,
    val itemId: Int,
)

/**
 * One rendered `INSERT`: its text and its bind arguments, in the order the placeholders appear.
 *
 * [arguments] is exactly the type `JdbcTransaction.exec` takes — each element pairs the column
 * type that will bind the value with the value itself, so the driver sets every parameter
 * through Exposed's own `IColumnType`, never through a value interpolated into [sql]. There are
 * always `4 × rows` of them, four per `VALUES` tuple, and their order is the column list's order
 * repeated per row: both come from one declaration, so they cannot drift apart.
 */
internal data class OrderingInsertStatement(
    val sql: String,
    val arguments: List<Pair<IColumnType<*>, Any?>>,
)

/**
 * One column of the insert, paired with the value it takes from a row and a position.
 *
 * The list of these below is the single source of truth for three things that must agree
 * exactly: which columns the statement names, how many placeholders each `VALUES` tuple gets,
 * and the order the arguments are bound in. Deriving all three from one declaration is what
 * makes a mismatch impossible rather than merely unlikely — a hand-maintained column list beside
 * a hand-maintained argument list is the classic way to write a statement that binds `item_id`
 * into `ordering`.
 */
private class OrderingInsertColumn(
    val column: Column<*>,
    val bind: (row: OrderingInsertRow, ordering: Int) -> Any,
)

/**
 * The complete column list of the insert, in the order the statement names them.
 *
 * Four columns, which is all of them that this module sets.
 * [BookmarkOrderingTable.id] is excluded on purpose: it is an identity column on every supported
 * engine, so naming it would either insert a NULL or fight the sequence, and the generated value
 * is never read here. `bookmark_ordering` has no `created_at` to set — it is the only one of the
 * six bookmark-owned tables without one.
 *
 * The retained implementation's column order comes from the map keys `save-ordering!` builds
 * (`type`, `item_id`, `user_id`, `ordering`); this one follows the table's declaration order.
 * Column *order* in an `INSERT` is not observable in the stored rows, and semantic identity —
 * the rows, the columns set and the parameter binding — is what fidelity means here (AAP §0.7.1).
 */
private val orderingInsertColumns: List<OrderingInsertColumn> = listOf(
    OrderingInsertColumn(BookmarkOrderingTable.userId) { row, _ -> row.userId },
    OrderingInsertColumn(BookmarkOrderingTable.type) { row, _ -> row.type },
    OrderingInsertColumn(BookmarkOrderingTable.itemId) { row, _ -> row.itemId },
    OrderingInsertColumn(BookmarkOrderingTable.ordering) { _, ordering -> ordering },
)

/**
 * The largest number of rows one `INSERT` carries: 15,000.
 *
 * Four placeholders per row puts a full statement at 60,000 parameters, under the 65,535 a
 * PostgreSQL or MySQL protocol message can address. H2 imposes no comparable limit, so the same
 * bound is applied everywhere rather than made a dialect decision — one statement shape on all
 * three engines is worth more than a few thousand extra rows on one of them.
 *
 * The practical consequence is that the bound is invisible: 1, 6, 100, 1,000 and 5,000 elements
 * all produce exactly one `INSERT`, matching the retained implementation's single statement — and
 * an empty ordering produces none. A second statement appears only above 15,000 elements — far beyond any ordering a
 * client can produce from a bookmark list — and even then the work stays bounded at
 * `ceil(n / 15000)` statements rather than growing per row.
 *
 * **Above 16,383 elements the chunking becomes observable, as a deviation recorded rather than
 * removed.** The retained single `INSERT` crosses the 65,535-parameter ceiling at 16,384 rows and the
 * driver refuses it — measured on PostgreSQL as a sanitized 500 with no rows committed, against this
 * implementation's 204 with all 16,384 rows committed, while 16,383 is 204 on both legs. That is QA
 * Issue 2, accepted deliberately: capping the list would break a working path to reproduce a driver
 * failure at a size the AAP never specifies. `backend/bookmarks/PARITY.md` §10.17 carries the measured
 * bracket and the reasoning, including why AAP §0.7.2's two-separately-committed-transactions contract
 * is untouched by chunking — every chunk runs inside the second transaction, so the number of commits
 * does not change.
 */
internal const val ORDERING_INSERT_MAX_ROWS_PER_STATEMENT: Int = 15_000

/**
 * Renders ONE multi-row `INSERT` covering every element of [rows].
 *
 * Pure: it reads [rows], [firstOrdering] and [quoting] and nothing else, touches no database,
 * and returns a value. The `ordering` written for the element at index `i` is
 * `firstOrdering + i`, which is what carries the zero-based positions across a chunk boundary
 * without renumbering from zero in the second statement.
 *
 * @param rows the chunk to render, in the order received. Never empty — an empty chunk would
 *   render `VALUES` with no tuple, which is a syntax error on every engine, and the caller that
 *   would produce one is a bug rather than an empty ordering (see [planOrderingInsertStatements],
 *   which issues no statement at all for an empty list).
 * @param firstOrdering the zero-based position of `rows[0]` within the whole submitted ordering.
 * @param quoting renders the table and column identifiers; see [OrderingIdentifierQuoting].
 * @return the statement text and its `4 × rows.size` arguments, ready for
 *   `JdbcTransaction.exec(sql, args, StatementType.INSERT)`.
 * @throws IllegalArgumentException if [rows] is empty or [firstOrdering] is negative — the
 *   `ordering` column is zero-based and a negative position would store one.
 */
internal fun renderOrderingInsert(
    rows: List<OrderingInsertRow>,
    firstOrdering: Int,
    quoting: OrderingIdentifierQuoting,
): OrderingInsertStatement {
    require(rows.isNotEmpty()) {
        "An ordering INSERT must carry at least one row: a VALUES list with no tuple is a syntax " +
            "error, and an empty submitted ordering issues no INSERT at all."
    }
    require(firstOrdering >= 0) {
        "bookmark_ordering.ordering is zero-based and assigned from list position, so the first " +
            "position of a chunk cannot be $firstOrdering."
    }

    val columns = orderingInsertColumns
    // One tuple of placeholders, built once and repeated: `(?, ?, ?, ?)`.
    val tuple = columns.joinToString(separator = ", ", prefix = "(", postfix = ")") { "?" }
    val sql = buildString {
        append("INSERT INTO ")
        append(quoting.table(BookmarkOrderingTable))
        append(" (")
        append(columns.joinToString(separator = ", ") { quoting.column(it.column) })
        append(") VALUES ")
        rows.indices.forEach { index ->
            if (index > 0) {
                append(", ")
            }
            append(tuple)
        }
    }

    // Values are bound, never interpolated: each pairs with the Exposed column type that sets
    // it, so the driver applies the same conversion the DSL would.
    val arguments = ArrayList<Pair<IColumnType<*>, Any?>>(rows.size * columns.size)
    rows.forEachIndexed { index, row ->
        val ordering = firstOrdering + index
        columns.forEach { column ->
            arguments.add(column.column.columnType to column.bind(row, ordering))
        }
    }

    return OrderingInsertStatement(sql = sql, arguments = arguments)
}

/**
 * Plans the whole insert phase: the statements that write [rows], in order.
 *
 * One statement for anything up to [maxRowsPerStatement] rows — which is every ordering a client
 * can realistically submit — and `ceil(rows.size / maxRowsPerStatement)` above it. Positions are
 * assigned by walking the list once, so the second statement continues where the first stopped
 * rather than restarting at zero.
 *
 * Pure, and total: an empty [rows] plans no statement, which is the one case where the retained
 * implementation issues no `INSERT` either (Toucan emits nothing for an empty sequence).
 * [ExposedBookmarkOrderingRepository.replaceOrdering] short-circuits before this for that case,
 * so the empty answer here is the same decision stated twice — deliberately, because the two
 * places would otherwise have to be read together to know that an empty ordering writes nothing.
 *
 * @param rows every row to write, in the order submitted.
 * @param maxRowsPerStatement the placeholder budget expressed in rows; see
 *   [ORDERING_INSERT_MAX_ROWS_PER_STATEMENT], which is what the repository passes. A parameter
 *   rather than a constant read directly so the chunk boundary is testable without building a
 *   15,001-element list for every assertion.
 * @param quoting renders the table and column identifiers; see [OrderingIdentifierQuoting].
 * @return the statements to execute in order, empty when [rows] is.
 * @throws IllegalArgumentException if [maxRowsPerStatement] is not positive — zero or a negative
 *   budget would chunk forever or produce empty statements.
 */
internal fun planOrderingInsertStatements(
    rows: List<OrderingInsertRow>,
    maxRowsPerStatement: Int,
    quoting: OrderingIdentifierQuoting,
): List<OrderingInsertStatement> {
    require(maxRowsPerStatement >= 1) {
        "An INSERT must carry at least one row per statement, so the per-statement row budget " +
            "cannot be $maxRowsPerStatement."
    }
    if (rows.isEmpty()) {
        return emptyList()
    }

    val statements = ArrayList<OrderingInsertStatement>(
        (rows.size + maxRowsPerStatement - 1) / maxRowsPerStatement,
    )
    var firstOrdering = 0
    rows.chunked(maxRowsPerStatement).forEach { chunk ->
        statements.add(renderOrderingInsert(chunk, firstOrdering, quoting))
        firstOrdering += chunk.size
    }
    return statements
}

/**
 * The Exposed implementation of [BookmarkOrderingRepository].
 *
 * ## Connection acquisition
 *
 * Both `transaction { }` blocks below are opened with **no arguments**, so Exposed resolves the
 * database from its own registry at the moment of the call rather than from anything this class
 * holds. That is deliberate and it is the whole of this class's state management: there is no
 * field, no companion value and no lazy delegate holding a `Connection`, a `DataSource` or a
 * `Database`, and construction performs no acquisition at all.
 *
 * Late resolution is load-bearing rather than tidy. The host hands the module a `DataSource` that
 * re-resolves the application database on **every** acquisition and asks that object — not the raw
 * pool — for the connection, so the application database's reentrant read lock applies
 * (`src/metabase/app_db/connection.clj:44-58`, with the dynamic var it reads at `:91-94`). That
 * lock is what the testing API holds exclusively while restoring the application database from a
 * dump; a module that had captured a pool at start-up would keep handing out connections in the
 * middle of a restore. It is also what makes one long-lived Spring context correct across H2,
 * PostgreSQL and MySQL, since the test harness and the engine matrix rebind that var after the
 * context exists.
 *
 * A direct consequence of the two-transaction contract is that this operation acquires **two**
 * connections in sequence, one per transaction, and returns each before taking the next. That is
 * correct, not a leak.
 *
 * ## What is not here
 *
 * No schema statement of any kind: nothing creates, alters or truncates a table, and there is no
 * schema-utility reference. `TRUNCATE` in particular is ruled out three times over — it is not
 * what the retained implementation issues, it ignores the `WHERE user_id = ?` scoping that is the
 * entire point of the delete, and on MySQL it is not transactional.
 *
 * No logging. The retained path logs nothing, statement-level observability comes from Exposed's
 * own SQL logging configured centrally, and the only values available to log here are a user id
 * and a list of item ids — which is precisely what must not be emitted at info level or above. A
 * log line here would therefore either duplicate what the framework already reports or leak what
 * it should not.
 *
 * ## Thread safety
 *
 * Stateless, so the single scanned instance serves every request thread. Dispatch is synchronous
 * on the caller's thread throughout: nothing here suspends, schedules, or hands work to an
 * executor. That is a requirement rather than a preference — the identity and permission bindings
 * the surrounding request relies on are thread-local in the retained runtime, and this repository
 * must not be the thing that moves work off the bound thread.
 */
@Repository
public class ExposedBookmarkOrderingRepository : BookmarkOrderingRepository {

    /**
     * Replaces the caller's ordering: one transaction that deletes, then one that inserts.
     *
     * The two `transaction { }` calls below are **sequential and non-nested**, and the delete is
     * alone in the first. If a future reader finds one transaction here, or three, it is wrong —
     * read the warning on [BookmarkOrderingRepository.replaceOrdering] before changing either.
     *
     * Between them sit two things whose position is equally load-bearing: the empty-list
     * short-circuit, and the item-id width check. Both are placed after the delete has committed
     * because that is where the retained statement pair puts the equivalent failure, and moving
     * either above the delete changes what the database holds after a refused replacement.
     *
     * @see BookmarkOrderingRepository.replaceOrdering for the full contract, the deliberate
     *   non-atomicity and the reason it must stay that way.
     */
    override fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int {
        // The OWNER id is narrowed here, before the delete, and that is faithful where it is: the
        // `WHERE user_id = ?` predicate below needs an `Int`, and on the retained leg a `user_id`
        // too wide for the column fails the DELETE itself — so nothing is written there either, and
        // no ordering row is removed. Raising one layer earlier reaches the same end state.
        //
        // The ITEM ids are deliberately NOT narrowed yet; see the block after the delete for why
        // moving that check later is a fidelity requirement rather than a style choice.
        val ownerId = toColumnValue(userId, FIELD_USER_ID)

        // -------------------------------------------------------------------------------------
        // Transaction 1 — the delete, and nothing else.       (`bookmark.clj:184`, `t2/delete!`)
        // -------------------------------------------------------------------------------------
        // `DELETE FROM bookmark_ordering WHERE user_id = ?`. The predicate is that one equality
        // and nothing more: not the type, not the item, and not a subset of the submitted rows.
        // Deleting every row for the user is what makes the submitted list a total ordering, and
        // it is what lets the next statement reuse positions the previous ordering held without
        // colliding on `unique_bookmark_user_id_ordering`.
        //
        // Column and table identifiers come from `BookmarkOrderingTable` rather than from a
        // string, so Exposed applies each engine's own case and quoting rules. The schema is
        // created with quoted identifiers, which H2 folds to upper case and PostgreSQL to lower,
        // so a spliced literal name would work on whichever engine its author happened to try.
        //
        // This commits when the block returns. That is the fidelity requirement.
        transaction {
            BookmarkOrderingTable.deleteWhere { BookmarkOrderingTable.userId eq ownerId }
        }

        // An empty submitted list means the delete was the whole operation. Toucan issues no
        // statement when given an empty sequence, so no INSERT is emitted here either — and the
        // second transaction is not opened at all, which also spares a pointless connection
        // acquisition. Returning zero rather than falling through keeps that decision in one
        // place and visible. Asked of `orderings` rather than of the narrowed rows because the
        // narrowing has not happened yet, and because an empty list has no item id to narrow: an
        // empty replacement must never be able to fail the width check.
        if (orderings.isEmpty()) {
            return 0
        }

        // -------------------------------------------------------------------------------------
        // The item-id width check — after the delete has committed, before any INSERT is issued.
        // -------------------------------------------------------------------------------------
        // The POSITION of this block is a fidelity requirement, not a tidiness one, and moving it
        // back above the delete is the defect QA recorded as Issue 6 (`item_id` = 2^63 - 1 left the
        // caller's previous ordering rows in place on this implementation while the retained one had
        // already emptied them).
        //
        // The retained implementation issues `t2/delete!` and then `t2/insert!` as two independent
        // statements with no surrounding transaction (`bookmark.clj:180-187`), and its only numeric
        // constraint on a submitted `item_id` is `ms/PositiveInt` — `pos-int?`, which admits every
        // positive `Long`. So an id beyond the 32-bit column reaches the driver on the retained leg:
        // the DELETE has already committed by then and the INSERT is what fails. Final state, zero
        // ordering rows for the caller. Checking the width before the delete produced the opposite
        // end state — the previous ordering preserved — which is a divergence the differential
        // comparison reads (AAP §0.7.2).
        //
        // Raising here rather than letting the driver raise is still the right refusal, for the
        // reason [toColumnValue] documents: an unchecked `toInt()` would WRAP a 33-bit id into a
        // plausible-looking small one and store a row pointing at nothing. What matters is that the
        // check runs after the delete commits and before any INSERT is issued, so no wrapped value
        // can ever be stored and no delete is skipped. Whether the throw lands just before the
        // second transaction opens or inside it is unobservable, so the connection that transaction
        // would acquire is not taken at all.
        val rows = orderings.map { entry ->
            OrderingInsertRow(
                userId = ownerId,
                type = entry.type,
                itemId = toColumnValue(entry.itemId, FIELD_ITEM_ID),
            )
        }

        // -------------------------------------------------------------------------------------
        // Transaction 2 — the insert.                         (`bookmark.clj:185-187`, `t2/insert!`)
        // -------------------------------------------------------------------------------------
        // A separate transaction, opened only now, committing separately. The delete above is
        // already durable at this point; if this fails, it stays that way.
        //
        // ONE multi-row `INSERT INTO bookmark_ordering (user_id, type, item_id, ordering) VALUES
        // (?,?,?,?), (?,?,?,?), …` — the shape `t2/insert!` over a sequence emits, and the reason
        // this is `exec` rather than `Table.batchInsert`: Exposed 1.3.0's batch executable sets
        // `isAlwaysBatch = true` and executes once PER ROW, so a 1,000-element ordering asked
        // PostgreSQL for 1,000 `INSERT`s where the retained implementation asks for one. The
        // statement `exec` builds inherits `isAlwaysBatch = false` and executes exactly once per
        // call. `StatementType.INSERT` is passed explicitly so Exposed classifies it as a write
        // and reaches `executeUpdate()` rather than inspecting the text.
        //
        // Statements are planned before any of them runs, and there is normally exactly one: the
        // 15,000-row budget (see `ORDERING_INSERT_MAX_ROWS_PER_STATEMENT`) is far above any
        // ordering a client can submit, so 1, 100, 1,000 and 5,000 elements each produce a single
        // statement. Above it the phase stays bounded — `ceil(n / 15000)` statements, all in this
        // one transaction, so the boundary changes how many parameters a single protocol message
        // carries and nothing a caller can observe.
        //
        // Positions come from the plan walking the list once in the order received: nothing sorts,
        // deduplicates or renumbers, so a list submitted in reverse is stored in reverse, a
        // duplicated `(type, item_id)` pair reaches the database and is rejected by
        // `unique_bookmark_user_id_type_item_id` exactly as it is today, and the positions continue
        // across a chunk boundary rather than restarting at zero.
        //
        // Nothing here softens a constraint failure. There is no `ON CONFLICT`, no `INSERT IGNORE`,
        // no `ON DUPLICATE KEY UPDATE` and no upsert of any kind — the plain `INSERT` is what makes
        // a violation throw, which is the behaviour the retained implementation has and the signal
        // the differential comparison reads. (The `ignore = false` this replaces said the same
        // thing through a flag.) Generated `id` values are neither requested nor read, so the
        // statement needs no `RETURNING`, which MySQL does not offer.
        //
        // Four columns are set per row, which is the complete list. `id` is a database default and
        // is never supplied; `bookmark_ordering` has no `created_at` to supply. Every identifier is
        // rendered by the transaction's own `identity`, so each engine's case and quoting rules
        // apply and no name is spliced in as a literal.
        transaction {
            val quoting = TransactionOrderingIdentifierQuoting(this)
            planOrderingInsertStatements(
                rows = rows,
                maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
                quoting = quoting,
            ).forEach { statement ->
                exec(statement.sql, statement.arguments, StatementType.INSERT)
            }
        }

        return rows.size
    }

    /**
     * [OrderingIdentifierQuoting] backed by a live transaction — the production implementation.
     *
     * Two delegations and no logic. `Transaction.identity` is what applies the engine's own case
     * folding and quoting, reaching through `db.identifierManager`, and it is the reason the
     * statement builder takes this as a collaborator instead of calling it directly: a builder
     * that needed a live transaction could not be unit-tested at all.
     *
     * `identity(Column)` deliberately renders the *unqualified* name, which is what an `INSERT`
     * column list takes; `fullIdentity` would qualify it with the table and be a syntax error
     * there.
     *
     * Private to this class and stateless apart from the transaction it wraps, so one is
     * constructed per insert phase and shared by every statement in it.
     */
    private class TransactionOrderingIdentifierQuoting(
        private val transaction: Transaction,
    ) : OrderingIdentifierQuoting {

        override fun table(table: Table): String = transaction.identity(table)

        override fun column(column: Column<*>): String = transaction.identity(column)
    }

    private companion object {

        /** Names [BookmarkOrderingTable.userId] in a width-check failure message. */
        const val FIELD_USER_ID: String = "user_id"

        /** Names [BookmarkOrderingTable.itemId] in a width-check failure message. */
        const val FIELD_ITEM_ID: String = "item_id"

        /**
         * Narrows an id to the width of the `integer` column that stores it, refusing to truncate.
         *
         * `user_id`, `item_id` and `ordering` are all 32-bit `integer` on every supported engine
         * (`resources/migrations/initialization/metabase_postgres.sql:71-77`,
         * `metabase_mysql.sql:52-63`, `metabase_h2.sql:283-289`), while the module carries ids as
         * `Long` — so one conversion is unavoidable, and the only question is what an unstorable
         * value does.
         *
         * A bare `toInt()` would wrap it: an id of 2^31 would be stored as a negative number, the
         * insert would succeed, and the row would point at nothing. That is a silent data fault and
         * strictly worse than any error. The retained implementation hands the value to the driver
         * and lets the database reject it as out of range; this raises first. Both outcomes are a
         * refused write with a non-success response and neither stores a wrong row.
         *
         * ### The refusal is interchangeable; its TIMING is not
         *
         * *Where* this is called from is a fidelity question and the caller decides it, not this
         * function. A submitted `item_id` beyond 32 bits passes `ms/PositiveInt` — `pos-int?` —
         * untouched, so the retained leg reaches its `t2/insert!` with the delete already committed
         * and fails there, leaving the caller with no ordering rows. Calling this before the delete
         * instead preserved the previous ordering, which QA measured as a divergence between the two
         * legs — same response, different database (Issue 6).
         * [ExposedBookmarkOrderingRepository.replaceOrdering]
         * therefore narrows `user_id` before the delete — whose own predicate needs it, and which the
         * retained delete would equally fail on — and every `item_id` after it, and that split is
         * asserted against a live database rather than left to prose.
         *
         * @param value the id to narrow.
         * @param field the column name, so the message says which value was rejected without
         *   restating the id — the value itself is included because it is the caller's own input,
         *   already present in the rejected request, and the message is unusable without it.
         * @return [value] as an `Int`, when it fits.
         * @throws IllegalArgumentException when it does not.
         */
        fun toColumnValue(value: Long, field: String): Int {
            require(value >= Int.MIN_VALUE.toLong() && value <= Int.MAX_VALUE.toLong()) {
                "bookmark_ordering.$field cannot store $value: the column is a 32-bit integer on " +
                    "every supported application database, and narrowing it would store a " +
                    "different value rather than fail."
            }
            return value.toInt()
        }
    }
}
