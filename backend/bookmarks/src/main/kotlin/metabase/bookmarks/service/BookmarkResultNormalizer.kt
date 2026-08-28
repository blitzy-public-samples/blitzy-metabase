/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf. The binding constraints are
 * the plan's: fidelity before taste (this is a port, so an "improvement" that changes an observable
 * value is a defect), the one-seam rule (this file names no interop-facade type and no retained-
 * runtime type — not as an import, not as a qualified reference, not as a string literal), no SQL
 * and no Exposed in the service layer (all statements live in `db/`), and purity — no I/O, no
 * clock, no randomness, no mutable field, no injected collaborator.
 *
 * Ported from the private function `normalize-bookmark-result`,
 * `src/metabase/bookmarks/models/bookmark.clj:46-70`, together with the private key helper
 * `unqualify-key` at lines 27-29 of the same file. Every step below carries the line range it
 * ports so a reviewer can diff the two side by side.
 */
package metabase.bookmarks.service

import metabase.bookmarks.web.dto.BookmarkResultDto
import org.springframework.stereotype.Component

/**
 * Turns one joined row of the bookmarks list query into one `GET /api/bookmark` response element.
 *
 * ### What it is a port of
 *
 * `bookmarks-for-user` (`src/metabase/bookmarks/models/bookmark.clj:127-178`) selects a five-branch
 * `UNION ALL` of the bookmark tables and LEFT JOINs the five item tables onto it, so every row it
 * returns carries the projections of *all* item types — with the four that did not match filled
 * with SQL `NULL`. The row is therefore wide, ambiguous and unusable as a response, and line 178
 * maps `normalize-bookmark-result` over it to make it narrow, unambiguous and identical for every
 * bookmark type. This class is that function, step for step.
 *
 * ### Input
 *
 * One row as produced by `db/BookmarksUnionQuery.kt`: a `Map<String, Any?>` keyed by the 21 SELECT
 * aliases the Clojure query declares at `bookmark.clj:131-151`. The aliases are dotted because
 * they come from `mdb/qualify`, which is `(keyword (str (name (table-name model)) "." (name
 * field)))` (`src/metabase/app_db/query.clj:74-80`) — hence `report_card.name`,
 * `report_dashboard.archived`, `collection.is_remote_synced` and so on. Three keys are undotted
 * because they are projected from the union subquery rather than qualified: `created_at`, `type`
 * and `item_id` (`bookmark.clj:131-133`).
 *
 * Note that `report_card.card_type` aliases the physical `card.type` column (`bookmark.clj:135`);
 * there is deliberately no alias that unqualifies to `type`, so the bookmark's own `type` can never
 * be shadowed by an item column.
 *
 * Any joined value may be `null`: that is what a LEFT JOIN that matched nothing produces, and it is
 * the signal this class reads to work out which item table actually owns the row.
 *
 * ### Output
 *
 * A [BookmarkResultDto], which mirrors the closed Malli map `BookmarkResult`
 * (`bookmark.clj:31-44`, `[:map {:closed true} …]`) member for member. Modelling the projection as
 * a fixed-arity type makes the closed-map guarantee structural rather than a runtime key list: an
 * extra key is not merely rejected, it cannot be constructed.
 *
 * Four members are always present and five are nullable. A `null` there means the key was ABSENT
 * from the Clojure output, not that it was present with a JSON `null` — the module's mapper is
 * configured `JsonInclude.NON_NULL` (`config/JacksonConfig.kt`, and the annotation is repeated on
 * the DTO itself) precisely so an absent key stays absent on the wire. `NON_NULL` drops nulls and
 * nothing else, so a `false` [BookmarkResultDto.remoteSynced] still serializes as `false`.
 *
 * ### Purity
 *
 * A total function of its argument. It reads no clock, opens no connection, logs nothing, holds no
 * state and mutates nothing the caller can observe — the two maps it builds are local. The same row
 * always yields an equal DTO, which is what lets the parity tests drive it with the exact Clojure
 * fixture (`test/metabase/bookmarks/models/bookmark_test.clj:13-26`) and no test double of any
 * kind. It is registered as a Spring component only so the service layer can inject it; it is
 * equally usable as `BookmarkResultNormalizer()`.
 *
 * Thread safety follows from the same property: the instance carries no field, so one shared
 * singleton serves every request thread.
 */
@Component
class BookmarkResultNormalizer {

    /**
     * Normalizes one joined bookmark row into the response shape.
     *
     * Ports `normalize-bookmark-result` (`bookmark.clj:46-70`) in nine steps, in the order the
     * Clojure performs them. The order is load-bearing twice over: the nil-removal of step 1 has to
     * precede the shadow-removal of steps 2-4 (otherwise an explicit `null` from a missed join
     * would beat a real value once the keys collapse), and the shadow-removal has to precede the
     * unqualification of step 5 (afterwards `collection.name` and `report_dashboard.name` are both
     * just `name` and can no longer be told apart).
     *
     * @param row one row of the list query, keyed by the SELECT aliases of `bookmark.clj:131-151`.
     * @return the response element for that bookmark; `null` members are keys the retained
     *   implementation omitted.
     * @throws IllegalStateException if the row carries no usable `type`, `item_id` or `name`. Those
     *   three are non-null in `BookmarkResult` (`bookmark.clj:36-39`) and unreachable in practice —
     *   `type` and `item_id` are projected unconditionally by every union branch, and the five
     *   ANDed `(archived = false OR archived IS NULL)` predicates (`bookmark.clj:163-166`) require
     *   a joined item row, which supplies the name. The throw exists so that an impossible row
     *   reports which bookmark it was rather than surfacing an opaque `NullPointerException`; it is
     *   not input validation, and no reachable input reaches it.
     */
    fun normalize(row: Map<String, Any?>): BookmarkResultDto {
        // -----------------------------------------------------------------------------------
        // Step 1 — drop nil-valued entries          (bookmark.clj:50, `remove (comp nil? second)`)
        // -----------------------------------------------------------------------------------
        // The predicate is `nil?`, NOT falsiness, and the difference is observable rather than
        // academic. `report_dashboard.archived` is `false` in the canonical fixture
        // (`bookmark_test.clj:21`) and survives this step; `collection.is_remote_synced` defaults to
        // `false` in the schema (`resources/migrations/058_update_migrations.yaml`, changeSet
        // v58.2025-11-19T00:00:00, `defaultValueBoolean: false`, nullable) so in production it is
        // `false` far more often than `true`, and it has to reach the wire as `false`. Filtering on
        // truthiness, on emptiness, or on `0` would silently delete both.
        //
        // Insertion order is preserved (see the `LinkedHashMap` note on step 5).
        val present = LinkedHashMap<String, Any>(row.size)
        for ((key, value) in row) {
            if (value != null) {
                present[key] = value
            }
        }

        // -----------------------------------------------------------------------------------
        // Steps 2-4 — remove the item projections that do not belong to this bookmark's type
        //                                                              (bookmark.clj:51-62)
        // -----------------------------------------------------------------------------------
        // Read the type from the INCOMING row, and compare the raw value. In the Clojure the three
        // `cond->` tests are `(not= (:type result) "…")` where `result` still names the function
        // parameter — a `let` binding is not in scope inside its own init expression — and the
        // comparison is a plain `not=` against the untouched value. Both details are reproduced
        // here. Reading from `present` instead would be equivalent (`type` is never nil, so step 1
        // never removes it) but this is the literal port.
        //
        // `FIELD_TYPE` serves as both the qualified and the unqualified name: the alias is projected
        // from the union subquery rather than through `mdb/qualify` (`bookmark.clj:132`), so it
        // carries no table prefix and step 5 leaves it untouched.
        val declaredType: Any? = row[FIELD_TYPE]

        // Step 2 (bookmark.clj:53-54) — exactly two keys, and the OMISSIONS are the feature. The
        // Clojure dissocs `:collection.description` and `:collection.name` only, leaving
        // `collection.authority_level`, `collection.is_remote_synced` and `collection.archived` in
        // place. That is how a card or dashboard bookmark inherits its collection's authority level
        // and remote-synced flag: the list query joins the collection disjunctively, through the
        // bookmark's own `collection_id` OR its dashboard's (`bookmark.clj:154-156`). Removing more
        // would strip real response fields; the `Bookmark` type in
        // `frontend/src/metabase-types/api/bookmark.ts:34-37` claims `is_remote_synced` appears only
        // for collection bookmarks, but that comment describes the frontend's belief and not this
        // endpoint's behaviour, and the frontend is a frozen consumer here.
        if (declaredType != TYPE_COLLECTION) {
            present.remove(KEY_COLLECTION_DESCRIPTION)
            present.remove(KEY_COLLECTION_NAME)
        }

        // Step 3 (bookmark.clj:57-58) — exactly one key. `document.archived` stays, for the same
        // reason as above: only the two shadowing projections are dropped.
        if (declaredType != TYPE_DOCUMENT) {
            present.remove(KEY_DOCUMENT_NAME)
        }

        // Step 4 (bookmark.clj:61-62) — exactly two keys.
        if (declaredType != TYPE_EXPLORATION) {
            present.remove(KEY_EXPLORATION_NAME)
            present.remove(KEY_EXPLORATION_DESCRIPTION)
        }

        // -----------------------------------------------------------------------------------
        // Step 5 — unqualify every key to its last dot segment   (bookmark.clj:27-29 and :63)
        // -----------------------------------------------------------------------------------
        // `report_dashboard.name` becomes `name`, `collection.authority_level` becomes
        // `authority_level`, and an undotted key such as `item_id` is unchanged.
        //
        // COLLISIONS ARE REAL AND MUST NOT THROW. After steps 1-4 the canonical fixture still holds
        // both `report_dashboard.archived` (`false`) and `collection.archived` (`true`), so this
        // step produces `archived` twice. The Clojure `zipmap` resolves that last-wins over an
        // unspecified iteration order, which is safe there only because `archived` is discarded in
        // step 8. A strict builder — `associateBy`-style, or anything that rejects a duplicate —
        // would fail the one unit test this function has.
        //
        // `LinkedHashMap` makes the outcome deterministic rather than merely non-throwing: the last
        // colliding entry in input order wins, and it wins the same way on every run and every JVM.
        // That is strictly stronger than the baseline and observationally identical to it, because
        // for each of the eight keys step 8 retains, at most one candidate survives steps 1-4 — a
        // bookmark's item joins are mutually exclusive, since only one of the five id columns of a
        // union branch is non-NULL (`bookmark.clj:75-125`).
        val normalized = LinkedHashMap<String, Any>(present.size)
        for ((key, value) in present) {
            normalized[unqualify(key)] = value
        }

        // -----------------------------------------------------------------------------------
        // Step 6 — the compound identifier                                  (bookmark.clj:64)
        // -----------------------------------------------------------------------------------
        // `(str (:type normalized-result) "-" (:item_id normalized-result))`, read from the
        // unqualified map exactly as the Clojure does. The result is the frontend's entity key
        // (`bookmark.ts:20,26`), so its rendering is part of the wire contract: `"dashboard-853"`,
        // never `"dashboard-853.0"` and never a grouped or suffixed number. [asLong] is what
        // guarantees that across engines — see the note there.
        val type = requiredString(normalized[FIELD_TYPE], FIELD_TYPE, normalized)
        val itemId = requiredLong(normalized[FIELD_ITEM_ID], normalized)
        val id = type + ID_SEPARATOR + itemId

        // -----------------------------------------------------------------------------------
        // Step 7 — `card_type` passes through unchanged                   (bookmark.clj:65-66)
        // -----------------------------------------------------------------------------------
        // The Clojure keywordizes a present, truthy `:card_type`, and the JSON encoder writes a
        // keyword as its bare name — so the wire value is `"question"`, exactly what the string
        // already is. `api_test.clj:84,86` assert the plain strings `"question"` and then `"model"`.
        // A round trip through a Kotlin enum would add a throw for an unrecognised value that the
        // baseline does not have, on a response path that performs no outbound validation, so the
        // value is carried verbatim below and this step is a deliberate no-op.

        // -----------------------------------------------------------------------------------
        // Steps 8 and 9 — project onto the eight retained keys, then add `id`
        //                                                               (bookmark.clj:67-70)
        // -----------------------------------------------------------------------------------
        // `select-keys` keeps only the eight named keys and leaves an absent key absent — it never
        // materializes it as an explicit nil. Reading exactly those eight out of `normalized` is
        // that projection, and a `null` here is the absence, which `JsonInclude.NON_NULL` then keeps
        // out of the JSON.
        //
        // `created_at` and `archived` are dropped here and never reach a response. Both are real
        // inputs to the query — `created_at` is the secondary sort key (`bookmark.clj:177`) and the
        // five `archived` flags are its WHERE clause (`bookmark.clj:163-166`) — and both are absent
        // from the five-key expectation at `bookmark_test.clj:27-31`.
        return BookmarkResultDto(
            id = id,
            type = type,
            itemId = itemId,
            name = requiredString(normalized[FIELD_NAME], FIELD_NAME, normalized),
            authorityLevel = asString(normalized[FIELD_AUTHORITY_LEVEL]),
            remoteSynced = asBoolean(normalized[FIELD_IS_REMOTE_SYNCED], normalized),
            cardType = asString(normalized[FIELD_CARD_TYPE]),
            description = asString(normalized[FIELD_DESCRIPTION]),
            display = asString(normalized[FIELD_DISPLAY]),
        )
    }

    // ===================================================================================
    // Private helpers — one concern each, so the nine steps above stay diffable
    // ===================================================================================

    /**
     * Ports `unqualify-key` (`bookmark.clj:27-29`), which is
     * `(-> (str/split (name k) #"\.") peek keyword)`: split on `.` and keep the LAST segment. A key
     * with no dot is returned unchanged, which is what leaves `item_id`, `type` and `created_at`
     * alone.
     *
     * The last *populated* segment is taken rather than simply everything after the final dot,
     * because `str/split` with no limit discards trailing empty strings — so a hypothetical
     * `"collection."` unqualifies to `collection` in the baseline, not to the empty string. No real
     * alias has a trailing dot (`mdb/qualify` always appends a field name), so this only matters for
     * exactness. A key made entirely of separators is returned as-is: the baseline would produce a
     * nil key there, and reproducing that would mean an unusable map rather than a faithful one.
     */
    private fun unqualify(key: String): String {
        val segments = key.split(QUALIFIER_SEPARATOR)
        val lastPopulated = segments.indexOfLast { it.isNotEmpty() }
        return if (lastPopulated < 0) key else segments[lastPopulated]
    }

    /**
     * Carries a text column through unchanged, mapping absence to `null`.
     *
     * The retained implementation never touches these values: `name`, `description`, `display`,
     * `authority_level` and `card_type` are read from the row and projected as they are. Nothing is
     * trimmed, defaulted, case-folded or validated here either — a blank description stays blank and
     * an unrecognised `card_type` is forwarded rather than rejected, exactly as the baseline
     * forwards it.
     *
     * The `toString` fallback exists only because the row is `Any?`-valued: every one of these
     * columns is a SQL `varchar` or `text`, so a driver hands back a `String` and the fallback is
     * unreachable in practice. It is a fallback rather than a throw because a response path that
     * performs no outbound validation must not acquire one here.
     */
    private fun asString(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        else -> value.toString()
    }

    /**
     * Coerces a numeric column to `Long`, mapping absence to `null`.
     *
     * `item_id` is a 32-bit `integer` column, but which boxed type reaches Kotlin depends on the
     * engine, the driver and the read path: `Integer`, `Long`, `BigInteger` and `BigDecimal` are all
     * possible. That matters because this value is formatted into the compound `id`
     * (`bookmark.clj:64`) and a bare `BigDecimal.toString()` can render `853.0`, which would corrupt
     * the frontend's entity key (`frontend/src/metabase-types/api/bookmark.ts:20,26`) while looking
     * plausible in a log. Narrowing through `Number.toLong()` first makes the rendering an integral
     * decimal — no fraction, no grouping, no suffix — for every one of those types.
     *
     * A textual digit string is accepted for the same defensive reason; anything unparseable yields
     * `null`, which the required-value helpers turn into a diagnostic naming the row.
     */
    private fun asLong(value: Any?): Long? = when (value) {
        null -> null
        is Long -> value
        is Number -> value.toLong()
        is CharSequence -> value.toString().trim().toLongOrNull()
        else -> null
    }

    /**
     * Coerces a boolean column to `Boolean`, mapping absence — and ONLY absence — to `null`.
     *
     * `null` here means the key was not in the row, which for `is_remote_synced` is the ordinary
     * case: a card, dashboard, document or exploration bookmark whose collection join missed has no
     * such column, step 1 removes it, and the key must not appear in the JSON at all. A `false`
     * value is a different thing entirely and must survive as `false` — see the note on step 1.
     *
     * `Boolean` covers PostgreSQL and H2. The numeric branch covers a driver that surfaces
     * MySQL/MariaDB's `TINYINT(1)` as an `Integer`, where the schema's own `${boolean.type}` maps to
     * `bit(1)`/`tinyint(1)`: zero is `false`, non-zero is `true`, which is that dialect's own
     * convention. The token branch covers a textual rendering of the same thing.
     *
     * @throws IllegalStateException for a non-null value that is none of those. The alternative —
     *   returning `null` — would silently delete a key the baseline emits, and coercing an unknown
     *   value to `true` or `false` would invent one; both are worse than a diagnostic for a state no
     *   supported engine produces.
     */
    private fun asBoolean(value: Any?, normalized: Map<String, Any>): Boolean? = when (value) {
        null -> null
        is Boolean -> value
        is Number -> value.toLong() != 0L
        else -> when (value.toString().trim().lowercase()) {
            in TRUE_TOKENS -> true
            in FALSE_TOKENS -> false
            else -> error(
                "Bookmark row carries a non-boolean '$FIELD_IS_REMOTE_SYNCED' of type " +
                    "${value.javaClass.name} (${describe(normalized)})",
            )
        }
    }

    /**
     * Reads one of the two mandatory text members, `type` and `name` (`bookmark.clj:37,39`).
     *
     * @throws IllegalStateException when the key is absent, with a message naming the field and the
     *   row. See the note on [normalize] for why that state is unreachable.
     */
    private fun requiredString(value: Any?, field: String, normalized: Map<String, Any>): String =
        asString(value) ?: error("Bookmark row has no '$field' (${describe(normalized)})")

    /**
     * Reads the mandatory `item_id` member (`bookmark.clj:38`).
     *
     * @throws IllegalStateException when the key is absent or holds a value [asLong] cannot narrow,
     *   with a message naming the row. See the note on [normalize] for why that state is
     *   unreachable.
     */
    private fun requiredLong(value: Any?, normalized: Map<String, Any>): Long =
        asLong(value) ?: error("Bookmark row has no usable '$FIELD_ITEM_ID' (${describe(normalized)})")

    /**
     * Renders the two identifying fields of a row for a diagnostic message.
     *
     * Deliberately narrow: it names the bookmark rather than dumping the row, because the row also
     * carries item names and descriptions that have no place in an exception message or a log.
     * Reads the map directly, so it cannot recurse into the helper that called it.
     */
    private fun describe(normalized: Map<String, Any>): String =
        "$FIELD_TYPE=${normalized[FIELD_TYPE] ?: ABSENT}, " +
            "$FIELD_ITEM_ID=${normalized[FIELD_ITEM_ID] ?: ABSENT}"

    /**
     * Literal keys, type values and tokens. Private to this class: they describe the shape of one
     * SQL projection and the retained function's own vocabulary, and nothing outside should couple
     * to them. The wire names themselves are owned by [BookmarkResultDto]'s Jackson annotations.
     */
    private companion object {

        /** The character `mdb/qualify` puts between table name and field (`app_db/query.clj:80`). */
        private const val QUALIFIER_SEPARATOR = '.'

        /** Joins the two halves of the compound identifier (`bookmark.clj:64`). */
        private const val ID_SEPARATOR = "-"

        // The three bookmark types steps 2-4 test for (bookmark.clj:53,57,61). `card` and
        // `dashboard` are absent on purpose: no step tests for them, because no item projection
        // shadows a card's or a dashboard's own columns.
        private const val TYPE_COLLECTION = "collection"
        private const val TYPE_DOCUMENT = "document"
        private const val TYPE_EXPLORATION = "exploration"

        // The five qualified aliases steps 2-4 remove (bookmark.clj:54,58,62), as projected at
        // bookmark.clj:142,145,147,149,150.
        private const val KEY_COLLECTION_NAME = "collection.name"
        private const val KEY_COLLECTION_DESCRIPTION = "collection.description"
        private const val KEY_DOCUMENT_NAME = "document.name"
        private const val KEY_EXPLORATION_NAME = "exploration.name"
        private const val KEY_EXPLORATION_DESCRIPTION = "exploration.description"

        // The eight unqualified keys `select-keys` retains (bookmark.clj:68-69). `created_at` and
        // `archived` are intentionally not among them.
        private const val FIELD_ITEM_ID = "item_id"
        private const val FIELD_TYPE = "type"
        private const val FIELD_NAME = "name"
        private const val FIELD_CARD_TYPE = "card_type"
        private const val FIELD_DESCRIPTION = "description"
        private const val FIELD_DISPLAY = "display"
        private const val FIELD_AUTHORITY_LEVEL = "authority_level"
        private const val FIELD_IS_REMOTE_SYNCED = "is_remote_synced"

        /** Stands in for a missing field in a diagnostic message. */
        private const val ABSENT = "<absent>"

        // Textual renderings of a boolean, for a driver that hands one back as text. Compared after
        // trimming and lower-casing.
        private val TRUE_TOKENS = setOf("true", "t", "yes", "y", "1")
        private val FALSE_TOKENS = setOf("false", "f", "no", "n", "0")
    }
}
