package metabase.bookmarks.web.dto

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The response body of `POST /api/bookmark/{model}/{id}`: the raw inserted bookmark row,
 * carried verbatim onto the wire.
 *
 * ## What this shape is, and what it deliberately is not
 *
 * The final expression of the Clojure handler is
 * `(first (t2/insert-returning-instances! bookmark-model {item-key id :user_id ...}))`
 * (`src/metabase/bookmarks/api.clj:53-58`, the user id coming from the dynamic
 * `*current-user-id*` var). What reaches the wire is therefore one **row** of one of the
 * five bookmark tables, not a normalized bookmark. This class reproduces that row and adds
 * nothing to it: no derivation, no normalization, no validation, no defaulting.
 *
 * It is emphatically **not** `BookmarkResultDto`, the element shape of `GET /api/bookmark`.
 * The two disagree about the meaning of `id`, which is the single easiest thing to get
 * wrong in this package:
 *
 * | | `BookmarkRowDto.id` (here) | `BookmarkResultDto.id` |
 * |---|---|---|
 * | JSON type | number | string |
 * | Value | the bookmark table's surrogate key | `"<type>-<item_id>"` |
 *
 * `src/metabase/bookmarks/api.clj:2-6` records why both exist: a bookmark is logically a
 * `(model, model-id)` tuple spread across several tables, so a per-table row id "is not a
 * good identifier for using in the API" — hence the compound identifier on the list
 * endpoint, built by `normalize-bookmark-result`
 * (`src/metabase/bookmarks/models/bookmark.clj:27-70`). The create endpoint nevertheless
 * returns the row id, and it must keep doing so:
 * `frontend/src/metabase/api/bookmark.ts:30-35` reads `bookmark.id` off this exact response
 * to build its `idTag("bookmark", bookmark.id)` cache tag, and `frontend/` is out of scope
 * for this port, so it cannot be adapted. Returning the normalized shape from the create
 * endpoint would silently break that cache tag.
 *
 * ## The frozen key set — four keys, for every type
 *
 * Each of the five bookmark tables has exactly four columns, so the raw row cannot have a
 * fifth key. That is the DDL speaking, not an interpretation of it:
 *
 *  - `resources/migrations/initialization/metabase_postgres.sql:98-103` (`card_bookmark`),
 *    `:168-173` (`collection_bookmark`), `:349-354` (`dashboard_bookmark`)
 *  - `resources/migrations/initialization/metabase_mysql.sql:68-72`, `:122-126`, `:227-231`
 *  - `resources/migrations/initialization/metabase_h2.sql:644-649`
 *  - `resources/migrations/057_update_migrations.yaml:324-354` (`document_bookmark`)
 *  - `resources/migrations/064/20260519_exploration_bookmark.yaml:16-44`
 *    (`exploration_bookmark`)
 *
 * | Bookmark type | Emitted key set |
 * |---|---|
 * | card | `id`, `user_id`, `card_id`, `created_at` |
 * | dashboard | `id`, `user_id`, `dashboard_id`, `created_at` |
 * | collection | `id`, `user_id`, `collection_id`, `created_at` |
 * | document | `id`, `user_id`, `document_id`, `created_at` |
 * | exploration | `id`, `user_id`, `exploration_id`, `created_at` |
 *
 * There is deliberately no `type` member and no `item_id` member. The bookmark type is
 * carried by the *name* of the item-id key, exactly as the database row carries it; either
 * addition would produce a fifth key and break the contract. `bookmark_ordering` — five
 * columns and no `created_at` (`resources/migrations/initialization/metabase_postgres.sql:71-77`)
 * — is a different table and no concern of this class.
 *
 * ## How one key name out of five is chosen
 *
 * Five nullable item-id members, plus `JsonInclude.Include.NON_NULL`: the four that do not
 * apply stay `null` and are dropped, leaving exactly four keys. The alternative shape — one
 * member holding a column name and its value, emitted through an any-getter map — was
 * rejected: it is harder to read, gives the serializer more room to surprise a reader, and
 * buys nothing that this declarative form does not already give.
 *
 * `NON_NULL` specifically, and never `NON_DEFAULT` or `NON_EMPTY`: either of those would
 * drop a legitimately zero-valued numeric member.
 *
 * The include setting is declared here as well as on the module's mapper on purpose. A DTO
 * whose entire contract is "exactly four keys" should not be breakable by a mapper
 * misconfiguration, and since the two settings are identical they cannot conflict.
 *
 * ## Wire names are pinned on the getters
 *
 * Every snake_case wire name is pinned explicitly, with the `JsonProperty` annotation on
 * the *getter* (`get:` use-site target) rather than on the constructor parameter. Measured
 * against Jackson 3.1.4, those two are not equivalent for serialization: with the Kotlin
 * module registered both forms emit `user_id`, but *without* it a constructor-parameter
 * annotation is invisible to the serializer and the property is emitted as `userId`. The
 * getter form is correct either way — which matters because this contract must not depend on
 * how the mapper happens to have been assembled. Explicit names also make the DTO immune to
 * a property-naming strategy, since Jackson applies such a strategy to implicit names only.
 * This DTO is serialized and never deserialized, so the getter is the accessor that decides
 * the wire form.
 *
 * The annotations come from `com.fasterxml.jackson.annotation` — the Jackson 2.x annotations
 * package — which is intentional rather than an oversight: Jackson 3's databind keeps its
 * annotations under that group id, the host application resolves them at 2.21, and that
 * package is delegated parent-first by the module classloader so both sides share one type.
 *
 * ## Every id is a JSON number
 *
 * `id`, `user_id` and the item-id member are numbers, never strings. The columns are
 * `integer`/`int` in the DDL above, and `test/metabase/bookmarks/api_test.clj` compares each
 * item-id key against `(u/the-id …)`, an integer, at `:18-20` (collection), `:22-24` (card),
 * `:33-35` (dashboard), `:172-174` (document) and `:211-213` (exploration).
 *
 * `frontend/src/metabase-types/api/bookmark.ts:24` declares `card_id?: string`. That
 * annotation is simply wrong about the runtime, and it is recorded here so no future reader
 * "corrects" this class into emitting a string: parity is measured against the retained
 * implementation, and `frontend/` is out of scope for this port.
 *
 * `Long` is used rather than `Int` for consistency with the module's other id signatures.
 * The two serialize identically as an unsuffixed JSON integer, so the choice is wire-neutral
 * and any narrowing or widening belongs at the service boundary, not in a serializer.
 *
 * ## created_at is a pre-rendered string
 *
 * `created_at` is the only timestamp on any `/api/bookmark` response — the list shape drops
 * it, because `normalize-bookmark-result`'s terminal `select-keys`
 * (`src/metabase/bookmarks/models/bookmark.clj:68-70`) does not retain it — so this class is
 * the sole place the per-engine lexical question arises, and the *format* matters as much as
 * the instant.
 *
 * The retained stack encodes any `java.time.temporal.Temporal` through
 * `metabase.util.date-2/format` (`src/metabase/server/middleware/json.clj:25-27`), which
 * selects its formatter from the runtime type
 * (`src/metabase/util/date_2.clj:59-67`, with an `Instant` re-zoned to UTC first at
 * `:91-93`):
 *
 *  - PostgreSQL and H2 store `timestamp with time zone`, so the value carries an offset —
 *    for example `2022-09-14T17:45:13.444716Z`.
 *  - MySQL and MariaDB store a naive `timestamp(6)`, so the value carries no offset at all —
 *    `2022-09-14T17:45:13.444716`.
 *  - Fractional seconds follow the ISO groups (0, 3, 6 or 9 digits, omitted when zero) and
 *    are never padded to a fixed width.
 *
 * The member is therefore a plain `String` holding the already-formatted ISO-8601 value, and
 * the producer — the service, over the value the repository read back — does the dialect-aware
 * formatting where the engine is actually known. That keeps the wire format explicit and
 * reviewable, leaves no room for a temporal serializer to emit an array, an epoch number or a
 * re-normalized fractional width, and turns the parity requirement (identical JSON type,
 * fractional-second precision and zone representation) into a direct string assertion. Where
 * a captured per-engine baseline disagrees with the reading above, the baseline wins and the
 * producer's formatter is adjusted.
 *
 * `created_at` is a database default (`DEFAULT now()`, `CURRENT_TIMESTAMP(6)`,
 * `LOCALTIMESTAMP`), so it is always read back from the inserted row and never predicted.
 * This class consequently holds no default, no clock access and no fallback value.
 *
 * ## Construction, and the layering behind it
 *
 * Two entry points, both of which keep the persistence layer out of this file — nothing here
 * names a repository, a row type or a table object:
 *
 *  1. the primary constructor, used with named arguments (`cardId = …`); and
 *  2. [forColumn], keyed by the item-id column's physical name as a plain `String`.
 *
 * A `String` key is what keeps both the persistence package and the interop SPI out of this
 * file: mapping a bookmark type to its physical column is the service's job, and the
 * wire-string-to-target bijection is owned there alone.
 *
 * ## Not a request shape
 *
 * This is a response body, so it carries no validation constraints: request validation of
 * `model` and `id` happens before the handler body runs. It is also not serialized on the
 * duplicate-create path, which answers 400 `"Bookmark already exists"`
 * (`src/metabase/bookmarks/api.clj:55-57`) with no body of this shape.
 *
 * @see BookmarkResultDto the normalized element shape of `GET /api/bookmark`
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class BookmarkRowDto(
    /**
     * The bookmark row's own surrogate primary key — `card_bookmark.id` and friends, an
     * auto-increment/identity `integer` column.
     *
     * Numeric, always present, and never the compound `"<type>-<item_id>"` identifier of the
     * list endpoint. The frontend depends on it directly
     * (`frontend/src/metabase/api/bookmark.ts:30-35`), and parity treats it as a canonicalized
     * field: it is asserted to be a positive integer and then replaced by a positional token,
     * because two legs of a differential run cannot generate the same key.
     */
    @get:JsonProperty("id")
    val id: Long,

    /**
     * `user_id` — the bookmarking user, an `integer` column that is `NOT NULL` on every
     * engine.
     *
     * The handler always writes the acting principal's id
     * (`src/metabase/bookmarks/api.clj:58`), so this is never absent and never `null`. Parity
     * compares it relationally: each leg's value equals its own fixture's user id.
     */
    @get:JsonProperty("user_id")
    val userId: Long,

    /**
     * `card_id` — populated for, and only for, a card bookmark
     * (`src/metabase/bookmarks/api.clj:27`; `card_bookmark` DDL).
     *
     * `null` for every other type, and dropped from the JSON by the class-level include
     * setting rather than emitted as `null`. Asserted at
     * `test/metabase/bookmarks/api_test.clj:22-24`.
     */
    @get:JsonProperty("card_id")
    val cardId: Long? = null,

    /**
     * `dashboard_id` — populated for, and only for, a dashboard bookmark
     * (`src/metabase/bookmarks/api.clj:28`; `dashboard_bookmark` DDL). Asserted at
     * `test/metabase/bookmarks/api_test.clj:33-35`.
     */
    @get:JsonProperty("dashboard_id")
    val dashboardId: Long? = null,

    /**
     * `collection_id` — populated for, and only for, a collection bookmark
     * (`src/metabase/bookmarks/api.clj:29`; `collection_bookmark` DDL). Asserted at
     * `test/metabase/bookmarks/api_test.clj:18-20`.
     */
    @get:JsonProperty("collection_id")
    val collectionId: Long? = null,

    /**
     * `document_id` — populated for, and only for, a document bookmark
     * (`src/metabase/bookmarks/api.clj:30`;
     * `resources/migrations/057_update_migrations.yaml:324-354`). Asserted at
     * `test/metabase/bookmarks/api_test.clj:172-174`.
     */
    @get:JsonProperty("document_id")
    val documentId: Long? = null,

    /**
     * `exploration_id` — populated for, and only for, an exploration bookmark
     * (`src/metabase/bookmarks/api.clj:31`;
     * `resources/migrations/064/20260519_exploration_bookmark.yaml:16-44`). Asserted at
     * `test/metabase/bookmarks/api_test.clj:211-213`.
     */
    @get:JsonProperty("exploration_id")
    val explorationId: Long? = null,

    /**
     * `created_at` — the row's database-assigned creation timestamp, already rendered as the
     * ISO-8601 string the retained stack emits for this engine.
     *
     * A JSON string, always present, offset-bearing on PostgreSQL and H2 and offset-free on
     * MySQL and MariaDB. See the class documentation for the formatter rule and for why the
     * rendering is the producer's responsibility rather than a serializer's.
     *
     * Declared last, after the five defaulted members, so the constructor is used with named
     * arguments — which is how the wrong item-id member gets caught at the call site instead
     * of on the wire.
     */
    @get:JsonProperty("created_at")
    val createdAt: String,
) {

    /**
     * The physical item-id column names, and the one factory that maps a name to a row.
     *
     * The names are the values of the `lookup` map in `src/metabase/bookmarks/api.clj:25-31`,
     * which is also what makes them the JSON keys above: the Clojure handler inserts under
     * the keyword form of the column name and returns the inserted row unchanged.
     *
     * Companion members are not serialized, so nothing here can affect the four-key contract.
     */
    companion object {

        /** Item-id column of `card_bookmark`. */
        const val CARD_ID_COLUMN: String = "card_id"

        /** Item-id column of `dashboard_bookmark`. */
        const val DASHBOARD_ID_COLUMN: String = "dashboard_id"

        /** Item-id column of `collection_bookmark`. */
        const val COLLECTION_ID_COLUMN: String = "collection_id"

        /** Item-id column of `document_bookmark`. */
        const val DOCUMENT_ID_COLUMN: String = "document_id"

        /** Item-id column of `exploration_bookmark`. */
        const val EXPLORATION_ID_COLUMN: String = "exploration_id"

        /**
         * The five column names, in the declaration order of the `lookup` map
         * (`src/metabase/bookmarks/api.clj:25-31`). Closed set: a sixth bookmark type would
         * need a new table, a new member above and a new branch in [forColumn].
         */
        val ITEM_ID_COLUMNS: List<String> = listOf(
            CARD_ID_COLUMN,
            DASHBOARD_ID_COLUMN,
            COLLECTION_ID_COLUMN,
            DOCUMENT_ID_COLUMN,
            EXPLORATION_ID_COLUMN,
        )

        /**
         * Builds the response row for the bookmark table whose item-id column is [column],
         * putting [itemId] in that one member and leaving the other four `null`.
         *
         * This is the seam-safe way in for the service layer: the item-id column is passed as
         * its physical name, so this file references neither the persistence package nor the
         * interop SPI's target vocabulary. The caller is expected to have obtained [column],
         * [id], [userId] and [createdAt] from the row it just inserted and read back.
         *
         * @param column one of [ITEM_ID_COLUMNS]; the physical item-id column of the bookmark
         *   table the row came from
         * @param itemId the bookmarked item's id, the value of that column
         * @param id the bookmark row's own surrogate key, as generated by the database
         * @param userId the bookmarking user's id
         * @param createdAt the row's `created_at`, already formatted for this engine
         * @return a row carrying exactly one non-null item-id member
         * @throws IllegalArgumentException if [column] is not one of the five known item-id
         *   columns, which would otherwise serialize as a three-key body
         */
        fun forColumn(
            column: String,
            itemId: Long,
            id: Long,
            userId: Long,
            createdAt: String,
        ): BookmarkRowDto =
            when (column) {
                CARD_ID_COLUMN ->
                    BookmarkRowDto(id = id, userId = userId, cardId = itemId, createdAt = createdAt)

                DASHBOARD_ID_COLUMN ->
                    BookmarkRowDto(id = id, userId = userId, dashboardId = itemId, createdAt = createdAt)

                COLLECTION_ID_COLUMN ->
                    BookmarkRowDto(id = id, userId = userId, collectionId = itemId, createdAt = createdAt)

                DOCUMENT_ID_COLUMN ->
                    BookmarkRowDto(id = id, userId = userId, documentId = itemId, createdAt = createdAt)

                EXPLORATION_ID_COLUMN ->
                    BookmarkRowDto(id = id, userId = userId, explorationId = itemId, createdAt = createdAt)

                else -> throw IllegalArgumentException(
                    "Unknown bookmark item-id column '" + column + "'; expected one of " +
                        ITEM_ID_COLUMNS.joinToString(", "),
                )
            }
    }
}
