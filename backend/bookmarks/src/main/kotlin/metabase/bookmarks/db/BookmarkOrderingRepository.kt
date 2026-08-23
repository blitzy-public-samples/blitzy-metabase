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
 * Three further invariants shape the code:
 *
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

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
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
     *  1. **Two independent statements**, with no surrounding transaction — see the warning below.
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
     *   store. See the implementation for why this is raised rather than truncated.
     */
    public fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int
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
     * @see BookmarkOrderingRepository.replaceOrdering for the full contract, the deliberate
     *   non-atomicity and the reason it must stay that way.
     */
    override fun replaceOrdering(userId: Long, orderings: List<BookmarkOrderingEntry>): Int {
        // Narrowed once, up front, so that a value too wide for the `integer` column fails before
        // anything has been written rather than between the two commits. The retained
        // implementation hands the value to the driver and lets the database reject it; this
        // rejects it one layer earlier. Both refuse the write and neither stores a wrong row,
        // which is the property that matters — and unlike an unchecked `toInt()`, neither silently
        // wraps a 33-bit id into a plausible-looking small one. See [toColumnValue].
        val ownerId = toColumnValue(userId, FIELD_USER_ID)
        val rows = orderings.map { entry ->
            OrderingRow(type = entry.type, itemId = toColumnValue(entry.itemId, FIELD_ITEM_ID))
        }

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
        // place and visible.
        if (rows.isEmpty()) {
            return 0
        }

        // -------------------------------------------------------------------------------------
        // Transaction 2 — the insert.                         (`bookmark.clj:185-187`, `t2/insert!`)
        // -------------------------------------------------------------------------------------
        // A separate transaction, opened only now, committing separately. The delete above is
        // already durable at this point; if this fails, it stays that way.
        //
        // `withIndex()` is the port of `map-indexed`: it walks the list in the order received and
        // pairs each element with its zero-based position, which is written verbatim into
        // `ordering`. Nothing sorts, deduplicates or renumbers, so a list submitted in reverse is
        // stored in reverse, and a duplicated `(type, item_id)` pair reaches the database and is
        // rejected by `unique_bookmark_user_id_type_item_id` exactly as it is today.
        //
        // `ignore = false` is stated explicitly because the alternative is a behaviour change
        // wearing a flag: `true` renders MySQL's `INSERT IGNORE`, which would swallow that very
        // constraint violation. `shouldReturnGeneratedValues = false` is what lets the driver batch
        // the statements for real — the generated `id` values are never read, and this operation
        // must not depend on `RETURNING`, which MySQL does not offer. Whether the rows arrive as
        // one multi-row statement or a batch is immaterial to fidelity: only the resulting rows,
        // their columns and their parameter binding are compared.
        //
        // Four columns are set per row, which is the complete list. `id` is a database default and
        // is never supplied; `bookmark_ordering` has no `created_at` to supply.
        transaction {
            BookmarkOrderingTable.batchInsert(
                rows.withIndex(),
                ignore = false,
                shouldReturnGeneratedValues = false,
            ) { (position, row) ->
                this[BookmarkOrderingTable.userId] = ownerId
                this[BookmarkOrderingTable.type] = row.type
                this[BookmarkOrderingTable.itemId] = row.itemId
                this[BookmarkOrderingTable.ordering] = position
            }
        }

        return rows.size
    }

    /**
     * One row's worth of already-narrowed values, held between the narrowing and the insert.
     *
     * Private and structural: it exists so the width check happens exactly once per value, before
     * the first statement runs, instead of inside the batch body where a failure would land
     * between the two commits. It is not part of any contract and deliberately does not escape
     * this class — [BookmarkOrderingEntry] is the type callers use.
     */
    private data class OrderingRow(val type: String, val itemId: Int)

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
         * refused write with a non-success response, neither stores a wrong row, and no assertion
         * in the ported suite or in the captured baselines distinguishes them — a submitted
         * `item_id` beyond 32 bits appears in none of them, because the request schema's only
         * numeric constraint is that it be positive.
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
