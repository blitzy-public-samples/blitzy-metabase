/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * WHAT THIS FILE REPLACES
 * -------------------------------------------------------------------------------------
 * Three statements, and only three:
 *
 *   1. the duplicate probe  — `(t2/exists? bookmark-model item-key id :user_id …)`
 *                             `src/metabase/bookmarks/api.clj:55-57`
 *   2. the insert + read-back — `(first (t2/insert-returning-instances! bookmark-model
 *                             {item-key id :user_id …}))`  `src/metabase/bookmarks/api.clj:58`
 *   3. the delete           — `(t2/delete! bookmark-model :user_id … item-key id)`
 *                             `src/metabase/bookmarks/api.clj:71-73`
 *
 * Nothing else. The permission check that precedes them (`api/read-check`,
 * `src/metabase/bookmarks/api.clj:54`) is the service's business through the interop
 * facade, the list query belongs to `BookmarksUnionQuery`, and the ordering replacement to
 * `BookmarkOrderingRepository`. Those three files own every SQL statement this module
 * issues, and no other file in the module touches the Exposed DSL — which is what reduces
 * the SQL-parity review to three files.
 *
 * USER-SPECIFIED RULES
 * -------------------------------------------------------------------------------------
 * `review_rules` reports "No user rules provided." — that one line is the whole document,
 * so no project rule governs this file and nothing below is written on a rule's behalf.
 * What binds instead is the plan, and these of its constraints shape every line here:
 *
 *  - ONE SEAM. `TargetKind` is the only facade type named here, and it is one of the eight
 *    types a ported module may reference. No retained-runtime type is named at all, in code
 *    or in a string literal — the build reads the constant pool of every class this module
 *    compiles and scans its sources for reflective lookups by name.
 *  - THE REPOSITORY NEVER CALLS THE FACADE. The pre-insert validation the retained model
 *    performs before a `collection_bookmark` INSERT arrives here as a plain callback; see
 *    [BookmarkRepository.create].
 *  - ONE TRANSACTION PER OPERATION, and the count is the fidelity claim rather than the
 *    presence: the create trio commits once, the delete commits once.
 *  - NO `RETURNING`, EVER. It is unavailable on MySQL, so one strategy is used on all three
 *    engines: insert, take the generated key, re-read the persisted row by it.
 *  - NO SCHEMA AUTHORITY. No schema utility is referenced, nothing is created or altered,
 *    and the six `Table` objects this file uses mirror the Liquibase-managed schema.
 *  - NOTHING IS CACHED. No connection, data source or database is held in a field, a
 *    companion object, a top-level value or a lazy delegate. Every statement acquires its
 *    connection through the host's gate, per transaction, so the module stays correct when
 *    the application database is rebound after the Spring context has started.
 *
 * Fidelity is semantic, never textual (the plan's §0.7.1 and its conflict C-6): two
 * independent SQL generators do not emit identical text, and the retained application
 * already varies its own identifier quoting per engine
 * (`src/metabase/app_db/connection.clj:101-109`). What is preserved is the rows, the
 * columns, the order and the parameter binding, on each of the three supported application
 * databases.
 *
 * There is deliberately no logger in this file. The statements are observable through
 * Exposed's own statement logging where a deployment enables it, and a log line here would
 * be the one place a user id or an item id could escape into a log at info level or above.
 */
package metabase.bookmarks.db

import metabase.compat.TargetKind
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.ZoneOffset

/**
 * One persisted bookmark row, exactly as the database holds it.
 *
 * ## Why "raw" is a contract and not a description
 *
 * `POST /api/bookmark/{model}/{id}` answers with the inserted row itself, not with a
 * normalized result: the retained handler returns whatever
 * `t2/insert-returning-instances!` produced (`src/metabase/bookmarks/api.clj:58`), and the
 * frontend reads `bookmark.id` straight off that response to build a cache tag
 * (`frontend/src/metabase/api/bookmark.ts:30-35`). `frontend/` is out of scope for this
 * port, so that consumer cannot be adjusted and the shape is frozen: four JSON keys — `id`,
 * `user_id`, the item-id column, and `created_at`. The differential parity suite compares
 * the complete top-level key set with no key added, dropped or renamed, and the JSON type of
 * every value, so a fifth field or a renamed one fails the gate rather than merely reading
 * oddly.
 *
 * This type is the persistence-layer half of that contract. It carries no JSON annotation
 * and no wire name: `web/dto/BookmarkRowDto` owns the wire form, and it is keyed by
 * [itemIdColumnName], which is why that name travels with the row instead of being recomputed
 * from a type discriminator further up.
 *
 * ## Why the item-id column's physical name is a field
 *
 * The JSON key differs per bookmark type — `card_id`, `dashboard_id`, `collection_id`,
 * `document_id`, `exploration_id` — because the retained handler inserts under the keyword
 * form of the physical column and returns the row unchanged
 * (`src/metabase/bookmarks/api.clj:25-31,58`). Normalizing the five to one name such as
 * `item_id` would produce a body no current client understands; the plan calls this out as
 * the single most consequential contract in the file. So the value and the name of the column
 * it came from are both here, and neither is inferred later.
 *
 * ## Why the timestamp's storage class travels with the row
 *
 * `created_at` is a database default on all three engines and is therefore read back rather
 * than predicted — but the engines do not store it in one shape: PostgreSQL and H2 hold
 * `timestamp with time zone` while MySQL and MariaDB hold a naive `timestamp(6)` with no zone
 * at all (see [TimestampStorage]). The retained stack's response reflects that difference
 * lexically, offset-bearing on the first two and offset-free on the third, and the parity
 * gate asserts the rendering as well as the instant.
 *
 * Rendering is the service's job, not this layer's — and the engine can only be resolved
 * inside a transaction ([Dialect.current]), which the service is not in. Rather than make the
 * service open a transaction of its own just to ask which engine it is talking to, the answer
 * is captured where it is already available: inside the transaction that read this row. The
 * instant is canonical ([createdAt]) and [timestampStorage] says how to render it. A test
 * double constructs both with no database in reach, which is the point.
 *
 * ## Why the offset travels too
 *
 * The instant alone is not enough to reproduce the retained rendering. On H2 the driver returns
 * `created_at` as an `OffsetDateTime` carrying the offset that was in force when the column's
 * `LOCALTIMESTAMP` default fired, and the retained response renders that offset verbatim
 * (`src/metabase/app_db/jdbc_protocols.clj:138-140` reads it as an `OffsetDateTime`;
 * `src/metabase/server/middleware/json.clj:26` renders it with `:iso-offset-date-time`). An
 * instant has no offset, so it would render as `Z` on every engine and diverge from the baseline
 * on any host that is not at UTC. [createdAtOffset] is that offset, captured in the same
 * transaction as the instant.
 *
 * @property id the row's own surrogate primary key, as generated by the database — never
 *   predicted, never the list endpoint's compound `"<type>-<item_id>"` identifier.
 * @property userId the owning user, one of the two values the INSERT supplies.
 * @property itemId the bookmarked item's id, the other one.
 * @property itemIdColumnName the physical name of the column [itemId] came from: one of
 *   `card_id`, `dashboard_id`, `collection_id`, `document_id` or `exploration_id`.
 * @property createdAt the row's database-assigned creation timestamp, normalized to a single
 *   instant regardless of what the driver handed back.
 * @property timestampStorage how the engine that produced this row stores `created_at`, for
 *   the caller that has to render [createdAt] the way the retained stack renders it.
 * @property createdAtOffset the offset the driver reported for [createdAt], for a
 *   [TimestampStorage.ZONED] engine that can report one other than UTC. `null` means "no offset
 *   was observed", which the renderer treats as UTC — the correct answer for PostgreSQL, whose
 *   driver normalises `timestamptz` to UTC, and for a test double that has no driver at all. It
 *   is deliberately last and defaulted so that a double naming the six fields it cares about
 *   stays valid.
 */
public data class BookmarkRow(
    public val id: Long,
    public val userId: Long,
    public val itemId: Long,
    public val itemIdColumnName: String,
    public val createdAt: Instant,
    public val timestampStorage: TimestampStorage,
    public val createdAtOffset: ZoneOffset? = null,
)

/**
 * What [BookmarkRepository.create] found: either the row it inserted, or that one was already
 * there.
 *
 * ## Why a value and not an exception
 *
 * The retained implementation turns the duplicate into `400 "Bookmark already exists"` with
 * `api/check` (`src/metabase/bookmarks/api.clj:55-57`), and that mapping — the status, the
 * message text, the response body — belongs to `service/BookmarkService` and
 * `web/BookmarkExceptionHandler`. A repository that threw would put an HTTP decision inside
 * the persistence layer and would scatter the message string across two files; returning a
 * value keeps both in one place and keeps this file free of HTTP semantics altogether.
 *
 * Sealed, so a caller that branches on the outcome is exhaustive with no default arm to hide
 * a case, and both members are singletons or data holders with meaningful equality, so a test
 * asserts on them directly.
 */
public sealed interface BookmarkCreateOutcome {

    /**
     * A row for this (user, item) pair already existed, so nothing was inserted and no
     * validation callback ran.
     *
     * The caller answers `400 "Bookmark already exists"`. Note what did *not* happen: the
     * retained `api/check` short-circuits before `t2/insert-returning-instances!` is ever
     * called, so the before-insert hook on `:model/CollectionBookmark`
     * (`src/metabase/bookmarks/models/bookmark.clj:189-191`) does not fire either. The port
     * reproduces that by not invoking the pre-insert callback on this path.
     */
    public data object AlreadyExists : BookmarkCreateOutcome

    /**
     * The row was inserted and read back within the same transaction.
     *
     * @property row the persisted row, whose `id` and `created_at` came from the database
     *   rather than from this process.
     */
    public data class Created(public val row: BookmarkRow) : BookmarkCreateOutcome
}

/**
 * The two bookmark-owned write paths of `/api/bookmark/{model}/{id}`: create, and delete.
 *
 * ## An interface, because the module's unit tests have no database
 *
 * This module's Gradle build declares no JDBC driver, no connection pool, no mocking library
 * and no Metabase test harness, and the settings script forbids a project-level repository
 * from which one could be fetched. `:bookmarks:test` therefore runs hermetically: the service
 * tests substitute a fake implementation of this interface built from plain Kotlin
 * collections. Everything that needs a live database — the golden-dataset SQL comparison, the
 * shaded-artifact and child-loader tests — lives in `:module-verification`.
 *
 * That is why **no Exposed type appears anywhere in this interface**: no table, no column, no
 * transaction, no result row, no database, no connection and no data source. Parameters are
 * the target, two ids and a callback; the return types are this file's own value types. A
 * single Exposed type in one signature would make a fake impossible to write and the whole
 * arrangement would collapse. `service/BookmarkService` depends on this interface and never
 * on [ExposedBookmarkRepository], by constructor injection.
 *
 * ## Ids are `Long` here and `Int` in the database, and the narrowing is deliberate
 *
 * The physical columns are 32-bit `integer` on every engine, while the interop facade speaks
 * `Long` for a permission target's id and the response DTO carries `Long` members. Mixing the
 * two silently is an easy and invisible bug, so the rule is stated once: **this boundary is
 * `Long`**, matching the facade and the DTO, and [ExposedBookmarkRepository] narrows to `Int`
 * exactly once per statement, with a range check rather than a truncation. Widening back out
 * of a row is lossless. A user id obtained from the facade as an `Int` widens on its way in
 * with no loss.
 *
 * ## What this interface deliberately does not do
 *
 *  - It performs **no** permission check. Authorization is the facade's, and only the create
 *    path has one at all (`src/metabase/bookmarks/api.clj:54`).
 *  - It performs **no** request validation. `model` and `id` are validated before the handler
 *    body runs (`src/metabase/bookmarks/api.clj:50-52`), so restating a positive-id rule here
 *    would only invent a failure mode for an input that cannot arrive.
 *  - It maps **nothing** to a status code. See [BookmarkCreateOutcome].
 */
public interface BookmarkRepository {

    /**
     * Creates one bookmark row for ([userId], [itemId]) in [target]'s bookmark table, unless
     * one is already there.
     *
     * Ports `src/metabase/bookmarks/api.clj:55-58` statement for statement, in **one**
     * transaction:
     *
     *  1. the duplicate probe — `t2/exists?` with the predicate
     *     `(item-id-column = itemId) AND (user_id = userId)` (`:55-57`);
     *  2. [preInsert], the port of the model's before-insert hook — see below;
     *  3. the INSERT of **exactly two columns**, the item-id column and `user_id`; `id` and
     *     `created_at` are database defaults and are not supplied (`:58`);
     *  4. the read-back of the persisted row by its generated key.
     *
     * One transaction and not three: the read-back has to see its own write, and the retained
     * `t2/insert-returning-instances!` is one logical statement that Exposed can only express
     * as two. The probe joins them rather than standing alone because splitting it off would
     * add a commit the retained implementation does not have.
     *
     * ## [preInsert] — what it is for, and why the repository cannot do it itself
     *
     * Toucan runs a before-insert hook on `:model/CollectionBookmark` which calls
     * `collection/check-allowed-content` for the target collection
     * (`src/metabase/bookmarks/models/bookmark.clj:189-191`). Under the enterprise
     * implementation that check throws for a collection whose type forbids this content, and
     * the request becomes a `400` carrying the thrown message. Exposed has no lifecycle hook,
     * so the plan invokes the check explicitly in the create sequence — and it has to land
     * *between* the duplicate probe and the INSERT, which is exactly where Toucan's hook fires.
     *
     * The check itself is a facade call, and a repository may not call the facade. So it
     * arrives as a plain function: the service passes a lambda that asks the facade for the
     * collection content decision when [target] is `COLLECTION`, and passes a no-op for the
     * other four targets. Consequences a reader should not have to rediscover:
     *
     *  - It runs **inside** the transaction, after the probe and before the INSERT. It does
     *    **not** run when the outcome is [BookmarkCreateOutcome.AlreadyExists], matching
     *    `api/check` short-circuiting before the hook could fire.
     *  - If it throws, the exception propagates unchanged and the transaction rolls back —
     *    which is what Toucan's hook does today when the content check throws.
     *  - Honest note about the cost: the callback's facade call acquires its **own** connection
     *    from the shared application-database pool while this transaction is open. That is
     *    acceptable here because at that moment the transaction has issued a single SELECT and
     *    holds no write locks, so the second acquisition cannot deadlock against it. It is
     *    nonetheless a real property of the design, and a future caller that passed a callback
     *    doing heavier work — or one taking write locks — would be changing that property.
     *  - It must not be used as a general-purpose interceptor. Its one purpose is the hook
     *    above; anything else placed in it inherits both bullets before this one.
     *
     * @param target which bookmark table to write, the same five-way choice the retained
     *   lookup map makes (`src/metabase/bookmarks/api.clj:25-31`).
     * @param itemId the bookmarked item's id. Validated upstream as a positive integer; a value
     *   outside the 32-bit range of the physical column is rejected rather than truncated.
     * @param userId the acting user's id, from the facade's current-user lookup.
     * @param preInsert invoked once inside the transaction, after the duplicate probe and
     *   before the INSERT, on the create path only.
     * @return [BookmarkCreateOutcome.Created] with the persisted row, or
     *   [BookmarkCreateOutcome.AlreadyExists] when a row for this pair was already present —
     *   which the caller answers with `400 "Bookmark already exists"`.
     * @throws IllegalArgumentException if an id cannot be represented by the physical `integer`
     *   column, since narrowing it would address a different row.
     * @throws IllegalStateException if the database reports no generated key, or if the row
     *   cannot be read back by that key. Both are broken invariants rather than user errors and
     *   are surfaced rather than papered over with a synthesised row.
     */
    public fun create(
        target: TargetKind,
        itemId: Long,
        userId: Long,
        preInsert: () -> Unit,
    ): BookmarkCreateOutcome

    /**
     * Deletes the caller's bookmark of [target] [itemId], if there is one.
     *
     * Ports `(t2/delete! bookmark-model :user_id … item-key id)`
     * (`src/metabase/bookmarks/api.clj:71-73`) as one statement in one transaction. The
     * predicate is `user_id` and the item-id column, and nothing else — no `id` filter, no row
     * limit, and no "check first, then delete" round trip, all three of which would change the
     * statement the retained implementation issues.
     *
     * ## Two absences that are the specification, not oversights
     *
     *  - **No permission check.** The retained endpoint has none: the delete is scoped by
     *    `user_id`, so a caller can only ever remove their own bookmark
     *    (`src/metabase/bookmarks/api.clj:64-74`). The port's request asked for enforcement on
     *    delete, and the plan's conflict C-7 resolves it as *fidelity wins*, because adding a
     *    check would change observable behaviour and break the parity gates. Adding one is a
     *    follow-on decision with its own approval, outside this pilot.
     *  - **No existence check.** The endpoint answers `204` with an empty body whether or not a
     *    row matched, so a miss is not an error and must not raise.
     *
     * ## The count is returned, and the caller must ignore it
     *
     * It is here because a statement that reports what it did is easier to test and to reason
     * about than one that reports nothing, and `:module-verification` asserts on it. It must
     * **not** reach the response: branching on it — `404` for zero rows, say — would change the
     * contract for a caller deleting an already-absent bookmark, which the retained
     * implementation answers `204`.
     *
     * @param target which bookmark table to delete from.
     * @param itemId the bookmarked item's id.
     * @param userId the acting user's id; the delete is scoped to it.
     * @return the number of rows deleted: `1` normally, `0` when there was nothing to delete.
     *   Never negative, and `0` is not an error.
     * @throws IllegalArgumentException if an id cannot be represented by the physical `integer`
     *   column, for the reason given on [create].
     */
    public fun delete(target: TargetKind, itemId: Long, userId: Long): Int
}

/**
 * The Exposed implementation: the only class in this module that issues the three statements
 * of `src/metabase/bookmarks/api.clj:55-58,71-73`.
 *
 * ## No state, by construction
 *
 * The class has no constructor parameter and no field. It holds no connection, no data source
 * and no database handle — not in a property, not in a companion object, not in a top-level
 * value and not behind a lazy delegate — and it opens nothing when it is constructed.
 *
 * That is three requirements at once rather than an aesthetic preference:
 *
 *  - Module initialization must be **total**. The route this module is mounted on is reached
 *    from an unconditional top-level definition in the retained route map, which is evaluated
 *    during the release ahead-of-time sweep, when no database exists. A bean whose constructor
 *    probed the database would break that build.
 *  - One Spring context must stay correct across all three engines. The test harness rebinds
 *    the application database *after* the context has started — to an in-memory H2 in the test
 *    alias, and to a different engine per continuous-integration job — and a captured handle
 *    would freeze whichever database existed first. A test asserts exactly this: it rebinds the
 *    application database under a live context and expects the next query to land on the new one.
 *  - Acquisition must pass through the host's gate. The data source the module is handed
 *    resolves the current application database on **every** acquisition and asks that object,
 *    rather than the raw pool, for the connection, so the reentrant read lock at
 *    `src/metabase/app_db/connection.clj:44-58` applies — the lock the retained testing API
 *    holds exclusively while restoring the application database from a dump. A second test
 *    takes that write lock and expects this module's acquisition to **block**. A cached
 *    connection, or a pool wrapped around the host's data source, would defeat both.
 *
 * `transaction { }` is consequently called with no arguments: it resolves the default database
 * registered once by `config/ExposedConfig`, at the moment of the call. It also joins an
 * outer transaction if one is already open on this thread — none is, since the module dispatches
 * synchronously on the request thread and nothing above this layer opens one — so each call
 * below is exactly one transaction, which is the fidelity claim the plan makes about them.
 *
 * ## Spring wiring
 *
 * The stereotype is on the implementation and never on [BookmarkRepository], so the bean is
 * discovered by the module's component scan and injected through the constructor of whatever
 * depends on the interface. Because it is scanned, it must **not** also be declared as a
 * `@Bean` in a configuration class: that would produce two candidates for one injection point.
 *
 * ## Isolation, retries and savepoints: none
 *
 * No isolation level is set, no retry is configured and no savepoint is taken. The retained
 * implementation has none of the three, and adding one would change how concurrent requests
 * interleave — which is behaviour, and behaviour is what the parity gates measure.
 */
@Repository
public class ExposedBookmarkRepository : BookmarkRepository {

    /**
     * Ports `src/metabase/bookmarks/api.clj:55-58` in one transaction. See
     * [BookmarkRepository.create] for the contract; what follows is why each statement is
     * shaped the way it is.
     *
     * **The probe.** `t2/exists?` compiles to `SELECT exists(SELECT 1 FROM … WHERE …)`
     * (Toucan 2's `toucan2/honeysql2.clj` builds precisely that). Exposed has no equivalent
     * scalar-`EXISTS` form that renders portably without a `FROM`, so the probe here is a
     * single-row lookup instead — one statement, one round trip, the same two-term predicate
     * with the same values bound in the same order (item-id column, then `user_id`, matching
     * `:55-57`). Fidelity is semantic and not textual, so what has to agree is the outcome, and
     * this agrees on every row of every engine. The explicit single-row limit states the intent
     * rather than relying on the query object applying one internally.
     *
     * **The INSERT.** Two columns, the item-id column and `user_id`, exactly as `:58` supplies
     * them. `id` and `created_at` are omitted so the database's own identity and default apply —
     * an identity sequence, `AUTO_INCREMENT` or an identity column for the first, and `now()`,
     * `CURRENT_TIMESTAMP(6)` or `LOCALTIMESTAMP` for the second.
     *
     * **The read-back.** The generated key is taken from the executed insert, never computed
     * and never assumed, and the row is then re-read by that key. This is one strategy for all
     * three engines because `RETURNING` does not exist on MySQL, and the alternative — reading
     * `created_at` from this process's clock — would put a value in the response that is not the
     * value in the database.
     *
     * The projection is explicit rather than `selectAll()`, and that is a requirement rather than
     * a style choice. `created_at` has to arrive carrying the offset the driver reported, which is
     * a different mapping of the same physical column
     * ([BookmarkTable.createdAtWithOffset]) — and Exposed identifies result-row columns by their
     * rendered SQL, so the two mappings are indistinguishable as keys and only one of them may be
     * in the select list. `selectAll()` would put the instant-only mapping there and the offset
     * would be lost before this method could read it. The four members listed are also exactly the
     * four the response body carries, so nothing is read that is not used.
     */
    override fun create(
        target: TargetKind,
        itemId: Long,
        userId: Long,
        preInsert: () -> Unit,
    ): BookmarkCreateOutcome {
        val table = bookmarkTableFor(target)
        val itemIdValue = narrowToColumnValue(itemId, ITEM_ID_PARAMETER, target)
        val userIdValue = narrowToColumnValue(userId, USER_ID_PARAMETER, target)

        return transaction {
            val alreadyBookmarked = !table.select(table.id)
                .where { (table.itemId eq itemIdValue) and (table.userId eq userIdValue) }
                .limit(1)
                .empty()

            if (alreadyBookmarked) {
                // The retained `api/check` short-circuits here, so no validation hook runs and
                // nothing is written. The caller turns this into 400 "Bookmark already exists".
                BookmarkCreateOutcome.AlreadyExists
            } else {
                // The port of the model's before-insert hook. Deliberately between the probe
                // and the INSERT, and deliberately not reached on the duplicate path above.
                preInsert()

                val insert = table.insert {
                    it[table.itemId] = itemIdValue
                    it[table.userId] = userIdValue
                }
                val generatedKey = insert.getOrNull(table.id) ?: error(
                    "The application database reported no generated key for the inserted " +
                        "${target.name} bookmark row, so the created row cannot be read back.",
                )

                val persisted = table
                    .select(table.id, table.userId, table.itemId, table.createdAtWithOffset)
                    .where { table.id eq generatedKey }
                    .singleOrNull() ?: error(
                    "The ${target.name} bookmark row inserted in this transaction could not be " +
                        "read back by its generated key.",
                )

                BookmarkCreateOutcome.Created(rowFrom(table, persisted))
            }
        }
    }

    /**
     * Ports `(t2/delete! bookmark-model :user_id … item-key id)`
     * (`src/metabase/bookmarks/api.clj:71-73`): one `DELETE`, one transaction, and a predicate
     * of exactly two terms bound in the retained statement's order — `user_id` first, then the
     * item-id column.
     *
     * No row limit is passed, because the retained statement has none; a limit would also make
     * the statement non-portable in a way that only shows up on one engine. Zero rows deleted is
     * returned as zero and is not an error: see [BookmarkRepository.delete] for why the caller
     * must ignore the count entirely, and for the two checks this path deliberately does not
     * perform.
     */
    override fun delete(target: TargetKind, itemId: Long, userId: Long): Int {
        val table = bookmarkTableFor(target)
        val itemIdValue = narrowToColumnValue(itemId, ITEM_ID_PARAMETER, target)
        val userIdValue = narrowToColumnValue(userId, USER_ID_PARAMETER, target)

        return transaction {
            table.deleteWhere { (table.userId eq userIdValue) and (table.itemId eq itemIdValue) }
        }
    }

    /**
     * The bookmark table each target owns — the port of elements 1 and 2 of the retained lookup
     * map (`src/metabase/bookmarks/api.clj:25-31`), which binds a model string to a bookmark
     * model and an item-id column.
     *
     * Both elements come from one object here, because [BookmarkTable] carries its item-id
     * column under a uniform name ([BookmarkTable.itemId]) while registering it under the
     * physical name of the table it belongs to. That is what lets the three statements above be
     * written once rather than five times, exactly as the retained implementation writes them
     * once and parameterises over the key.
     *
     * Exhaustive over all five members with **no** `else` arm: a sixth bookmark type would fail
     * compilation here, which is where it should fail, rather than falling through to a runtime
     * error on a request the model enum already accepts.
     */
    private fun bookmarkTableFor(target: TargetKind): BookmarkTable = when (target) {
        TargetKind.CARD -> CardBookmarkTable
        TargetKind.DASHBOARD -> DashboardBookmarkTable
        TargetKind.COLLECTION -> CollectionBookmarkTable
        TargetKind.DOCUMENT -> DocumentBookmarkTable
        TargetKind.EXPLORATION -> ExplorationBookmarkTable
    }

    /**
     * Reads one persisted row into a [BookmarkRow].
     *
     * Only called inside the transaction that executed the read, which is what makes the
     * timestamp storage class resolvable at all: the engine is a property of the transaction in
     * scope, and [Dialect.current] is legal nowhere else. Reading it here rather than letting the
     * service ask later is also what keeps the service out of a transaction of its own.
     *
     * The three ids widen from the columns' 32-bit `integer` to `Long` without loss, and
     * `created_at` is read through [BookmarkTable.createdAtWithOffset] — the offset-preserving
     * mapping the projection above selects — then split into the instant the row carries and the
     * offset the response renders it at. Splitting here rather than later keeps the offset with the
     * transaction that observed it, which is the only place it exists: nothing downstream can
     * recover it from the instant.
     */
    private fun rowFrom(table: BookmarkTable, persisted: ResultRow): BookmarkRow {
        val createdAt = persisted[table.createdAtWithOffset]
        return BookmarkRow(
            id = persisted[table.id].toLong(),
            userId = persisted[table.userId].toLong(),
            itemId = persisted[table.itemId].toLong(),
            itemIdColumnName = table.itemId.name,
            createdAt = createdAt.toInstant(),
            timestampStorage = Dialect.current().timestampStorage,
            createdAtOffset = createdAt.offset,
        )
    }

    /**
     * Narrows a boundary `Long` id to the `Int` the physical column holds, refusing rather than
     * truncating.
     *
     * The columns are 32-bit `integer` on all three engines, so a value outside that range
     * cannot match any row — but `toInt()` on such a value does not fail, it wraps, and a wrapped
     * value addresses a **different, existing** row. That is the one failure mode this file must
     * not have: it would let a create silently collide with another item's bookmark, or a delete
     * remove one.
     *
     * The retained implementation reaches this case differently — it passes the wide value to the
     * driver and the engine rejects it — so both implementations fail, and neither returns a
     * wrong row. Failing here, before a statement is issued, additionally names the parameter
     * that was wrong. Note that no positivity check is made: `model` and `id` are validated
     * before the handler body runs (`src/metabase/bookmarks/api.clj:50-52`), and restating that
     * rule here would invent a failure for an input that cannot arrive.
     */
    private fun narrowToColumnValue(value: Long, parameterName: String, target: TargetKind): Int {
        require(value in COLUMN_VALUE_RANGE) {
            "Cannot address a ${target.name} bookmark row with $parameterName=$value: the column " +
                "is a 32-bit integer on every supported application database, and narrowing the " +
                "value would address a different row."
        }
        return value.toInt()
    }

    /**
     * Diagnostic parameter names and the range check's bound. Private, and holding no
     * connection, data source or database — see the note on the class.
     */
    private companion object {

        /** Name of the item-id parameter, for the range check's message. */
        private const val ITEM_ID_PARAMETER: String = "itemId"

        /** Name of the user-id parameter, for the range check's message. */
        private const val USER_ID_PARAMETER: String = "userId"

        /**
         * Values the physical `integer` columns can hold. The negative half is included because
         * the check exists to catch a value that would wrap, not to re-validate a request.
         */
        private val COLUMN_VALUE_RANGE: LongRange =
            Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    }
}
