package metabase.bookmarks.web.dto

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import java.util.Collections

/**
 * One element of the `PUT /api/bookmark/ordering` request body.
 *
 * ## What this ports
 *
 * The retained implementation declares the element schema as Malli:
 *
 * ```clojure
 * ;; src/metabase/bookmarks/api.clj:19-23
 * (def BookmarkOrderings
 *   [:sequential [:map
 *                 [:type Models]
 *                 [:item_id ms/PositiveInt]]])
 * ```
 *
 * where `Models` is `(into [:enum] ["card" "dashboard" "collection" "document" "exploration"])`
 * (`src/metabase/bookmarks/api.clj:14-17`) and `ms/PositiveInt` is
 * `[:int {:min 1, :description "value must be an integer greater than zero."}]`
 * (`src/metabase/util/malli/schema.clj:138-146`).
 *
 * Neither map entry carries `{:optional true}`, so **both are required** and a missing key is a
 * 400 today. The committed OpenAPI artifact corroborates that independently: the element schema
 * under `/api/bookmark/ordering` -> `put.requestBody` declares `required: ["type", "item_id"]`
 * and `item_id` as `{"type": "integer", "minimum": 1}` carrying the same description string.
 *
 * ## Exactly two wire members — no more
 *
 * `save-ordering!` narrows every submitted element with `(select-keys % [:type :item_id])` before
 * writing it (`src/metabase/bookmarks/models/bookmark.clj:180-187`), so those two keys are the
 * entire contract. `bookmark_ordering` is `(id, user_id, type varchar(255), item_id, ordering)`
 * (`resources/migrations/initialization/metabase_postgres.sql:71-77`) — note it has **no
 * `created_at` column**, unlike the five bookmark tables, so nothing timestamp-shaped belongs
 * here. The fixed frontend consumer agrees: `interface BookmarkOrdering { type: BookmarkType;
 * item_id: number; }` (`frontend/src/metabase-types/api/bookmark.ts:40-43`).
 *
 * ## Five accepted types, not three and not four
 *
 * [ACCEPTED_TYPES] holds all five values `Models` enumerates. Three would reject
 * `{"type": "document"}` and `{"type": "exploration"}` outright, and the committed OpenAPI
 * artifact's four-member enum is stale relative to the code rather than a contract to preserve —
 * the Clojure source is the behavioural authority, and regenerating that artifact with
 * `"exploration"` added is a separate, deliberate correction owned by the OpenAPI descriptors,
 * not something to "fix" by narrowing validation here.
 *
 * The values stay **lowercase** on the wire and in the database. `bookmark_ordering.type` is
 * compared against the union query's SQL string literals `'card'`, `'dashboard'`, `'collection'`,
 * `'document'` and `'exploration'` in the three-way ordering join
 * (`src/metabase/bookmarks/models/bookmark.clj:72-125` and `:157-160`). An upper-cased value
 * reaching that column would not error — it would silently miss the join and return a wrongly
 * ordered `GET /api/bookmark`. The uppercase target vocabulary of the interop SPI therefore has
 * no place in this class; translating a wire string to that vocabulary is the service layer's job.
 *
 * ## Why both properties are nullable with a `null` default
 *
 * This is a deliberate validation mechanism rather than laxity, and each alternative fails
 * differently:
 *
 *  - A **non-null property with a non-null default** would let a *missing* key deserialize to the
 *    default and pass validation silently. Malli rejects a missing key, so that would be a
 *    behavioural regression invisible to the caller.
 *  - A **non-null property with no default** turns a missing key into a `jackson-module-kotlin`
 *    instantiation failure — `HttpMessageNotReadableException`, a *different* translation path
 *    with a different response body.
 *  - **Nullable with a `null` default** routes both "key absent" and "key explicitly null" into
 *    bean validation, which raises `MethodArgumentNotValidException`: the single uniform path the
 *    exception handler already declares for this body, translated into the Malli-shaped 400 whose
 *    JSON carries exactly the two top-level keys `errors` and `specific-errors`.
 *
 * Because the declared types are nullable, [validatedType] and [validatedItemId] exist so that no
 * consumer has to write `!!`.
 *
 * ## Wire names are pinned, on both use sites
 *
 * The snake_case names are stated explicitly rather than delegated to a global naming strategy, so
 * this class is correct whatever the mapper is configured with. Each is applied at **two** use
 * sites on purpose: `@param:` names the primary-constructor parameter, which is what the creator
 * binds during deserialization, and `@get:` names the getter, which is what serialization reads.
 * An un-targeted annotation would land on the parameter alone today and on the field as well in a
 * future Kotlin release — a silent change of meaning, and a compiler warning that becomes an error
 * under `-PbackendWarningsAsErrors=true`. Being explicit fixes the behaviour at both ends and
 * leaves nothing for a compiler default to decide.
 *
 * ## Constraint messages are baseline-driven
 *
 * The `message` attribute on [itemId]'s [Positive] constraint is the verbatim `ms/PositiveInt`
 * description from `src/metabase/util/malli/schema.clj:141`, including its trailing period;
 * Jakarta's default (`must be greater than 0`) would not match the retained error body. The other
 * two messages are seeded from the shapes the retained humanizer is observed to emit elsewhere in
 * the repository — `missing required key, received: nil` and
 * `should be either "a", "b" ... or "z", received: <value>` — minus the `, received: <value>`
 * suffix, which is rendered from the rejected value and so belongs to the exception handler rather
 * than to a static attribute. The **captured differential baseline is final**: the error mapping is
 * implemented from the responses the retained implementation actually emits, not from a reading of
 * what they ought to look like. Whoever runs the differential suite should adjust the `message`
 * attributes *here*, in one place, rather than patching bodies in the exception handler.
 *
 * ## Order is load-bearing — this class must not touch it
 *
 * The repository assigns the zero-based `ordering` column by **list position**, porting
 * `(map-indexed #(assoc %2 :user_id user-id :ordering %1))`
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`), and the retained tests assert that the
 * subsequent `GET /api/bookmark` order equals the submitted order — including a re-ordering leg
 * (`test/metabase/bookmarks/api_test.clj:141-165`, `:185-193`, `:224-232`). This class therefore
 * implements no `Comparable`, exposes no comparator, and performs no normalization,
 * de-duplication or sorting of any kind. A duplicated element must reach the database and be
 * rejected by `unique_bookmark_user_id_type_item_id` exactly as it is today.
 *
 * Instances are immutable and carry no state beyond the two wire values, so they are safe to
 * share across threads. Dispatch is synchronous on the caller's thread throughout; nothing here
 * suspends, schedules or defers.
 *
 * Each member is documented on its own declaration below rather than with a `@property` tag here,
 * so there is exactly one place to read — and to correct — per wire field.
 */
data class BookmarkOrderingDto(
    /**
     * The bookmarked model as a lowercase wire string — `card`, `dashboard`, `collection`,
     * `document` or `exploration`.
     *
     * Ports the `[:type Models]` entry of `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:22`, with `Models` at `:14-17`).
     *
     * [NotNull] is required *in addition to* [Pattern] because [Pattern] passes a `null` value by
     * specification; without it, an absent or explicitly null `type` would validate. [Pattern]
     * itself is anchored with `\A` and `\z` so nothing but one of the five exact values matches —
     * not a substring, not a differently cased spelling such as `Card`, and not a value from the
     * frontend's wider bookmark-type union such as `snippet`, which this endpoint has never
     * accepted.
     */
    @param:JsonProperty(WIRE_NAME_TYPE)
    @get:JsonProperty(WIRE_NAME_TYPE)
    @field:NotNull(message = MESSAGE_TYPE_REQUIRED)
    @field:Pattern(regexp = TYPE_PATTERN, message = MESSAGE_TYPE_INVALID)
    val type: String? = null,

    /**
     * The bookmarked item's id: a JSON **number**, never a string, and `>= 1`.
     *
     * Ports the `[:item_id ms/PositiveInt]` entry of `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:23`, with `ms/PositiveInt` at
     * `src/metabase/util/malli/schema.clj:138-146`).
     *
     * Declared `Long` rather than `Int`: the service layer works in `Long` ids throughout, and
     * JSON renders both as an unsuffixed integer, so `Long` is wire-neutral and removes a
     * conversion at the service boundary. The underlying column is a 32-bit `integer`
     * (`resources/migrations/initialization/metabase_postgres.sql:75`); a value beyond that range
     * is rejected by the database exactly as it is today, and is deliberately not pre-screened
     * here, because the retained implementation does not pre-screen it either.
     *
     * [Positive] enforces `ms/PositiveInt`'s `:min 1`, so `0` and negative values are rejected;
     * [NotNull] is separate because [Positive], like every Jakarta value constraint, passes `null`.
     *
     * ### A fractional number is rejected before validation, by the mapper
     *
     * `ms/PositiveInt` is `[:int ...]`, so `1.5` is not merely out of range for the retained
     * schema -- it is the wrong type, and the retained endpoint answers 400. No constraint on this
     * property can reproduce that, because Jackson's `ACCEPT_FLOAT_AS_INT` is enabled by default
     * and truncates `1.5` to `1` during binding: [Positive] would then be handed a `1` and pass it,
     * and the request would succeed while writing an ordering row for an item the caller never
     * named. `config/JacksonConfig.kt` therefore DISABLES that feature on the module's mapper, and
     * the failure arrives as an unreadable body that `web/BookmarkExceptionHandler.kt` maps to the
     * same 400 validation shape. The constraints here are the range check; the type check is the
     * mapper's, and it has to be.
     */
    @param:JsonProperty(WIRE_NAME_ITEM_ID)
    @get:JsonProperty(WIRE_NAME_ITEM_ID)
    @field:NotNull(message = MESSAGE_ITEM_ID_REQUIRED)
    @field:Positive(message = MESSAGE_ITEM_ID_POSITIVE)
    val itemId: Long? = null,
) {

    /**
     * [type] as a non-null value.
     *
     * Valid only **after** bean validation has passed. Provided so collaborators — the service
     * layer mapping this element onto the repository's ordering-row input — never need `!!`.
     *
     * @throws IllegalStateException if read on an instance whose `type` is still null, which can
     *   only happen if the instance never went through validation
     */
    @get:JsonIgnore
    val validatedType: String
        get() = checkNotNull(type) {
            "BookmarkOrderingDto.type is null: read validatedType only after bean validation has passed"
        }

    /**
     * [itemId] as a non-null value.
     *
     * Valid only **after** bean validation has passed, on the same terms as [validatedType].
     *
     * @throws IllegalStateException if read on an instance whose `item_id` is still null
     */
    @get:JsonIgnore
    val validatedItemId: Long
        get() = checkNotNull(itemId) {
            "BookmarkOrderingDto.itemId is null: read validatedItemId only after bean validation has passed"
        }

    companion object {

        /** Wire name of [type]. Pinned explicitly rather than left to a naming strategy. */
        const val WIRE_NAME_TYPE: String = "type"

        /** Wire name of [itemId]. The wire form is snake_case; the Kotlin property is not. */
        const val WIRE_NAME_ITEM_ID: String = "item_id"

        /** `"card"` — `src/metabase/bookmarks/api.clj:17`. */
        const val TYPE_CARD: String = "card"

        /** `"dashboard"` — `src/metabase/bookmarks/api.clj:17`. */
        const val TYPE_DASHBOARD: String = "dashboard"

        /** `"collection"` — `src/metabase/bookmarks/api.clj:17`. */
        const val TYPE_COLLECTION: String = "collection"

        /** `"document"` — `src/metabase/bookmarks/api.clj:17`. */
        const val TYPE_DOCUMENT: String = "document"

        /** `"exploration"` — `src/metabase/bookmarks/api.clj:17`. */
        const val TYPE_EXPLORATION: String = "exploration"

        /**
         * The five accepted `type` values, in the declaration order of `Models`
         * (`src/metabase/bookmarks/api.clj:14-17`).
         *
         * Insertion-ordered and immutable, so a consumer that renders it — an OpenAPI enum, an
         * error message listing the permitted values — gets a stable order without sorting it.
         * This set and [TYPE_PATTERN] are built from the same five constants above, so the
         * accepted vocabulary is stated exactly once.
         */
        val ACCEPTED_TYPES: Set<String> = Collections.unmodifiableSet(
            linkedSetOf(TYPE_CARD, TYPE_DASHBOARD, TYPE_COLLECTION, TYPE_DOCUMENT, TYPE_EXPLORATION),
        )

        /**
         * Anchored regular expression accepting exactly [ACCEPTED_TYPES].
         *
         * `\A` and `\z` anchor to the absolute start and end of the input, so a trailing newline
         * cannot slip past — `$` would match before a final line terminator. A compile-time
         * constant because a Jakarta constraint's `regexp` attribute must be one; it is
         * concatenated from the five constants above so the values are never restated.
         */
        const val TYPE_PATTERN: String = "\\A(?:" + TYPE_CARD + "|" + TYPE_DASHBOARD + "|" +
            TYPE_COLLECTION + "|" + TYPE_DOCUMENT + "|" + TYPE_EXPLORATION + ")\\z"

        /**
         * Verbatim `ms/PositiveInt` description from `src/metabase/util/malli/schema.clj:141`,
         * trailing period included — the schema's `:error/fn` returns exactly this text when an
         * `item_id` is present but fails `:min 1`. Jakarta's default `must be greater than 0`
         * would not match the retained response body.
         */
        const val MESSAGE_ITEM_ID_POSITIVE: String = "value must be an integer greater than zero."

        /**
         * An **absent** key is a *map-level* Malli failure, not a child-schema one, so
         * `ms/PositiveInt`'s `:error/fn` never runs for it and this message is deliberately
         * different from [MESSAGE_ITEM_ID_POSITIVE].
         *
         * A key sent as an explicit `null` is a different failure and earns a different text: the
         * entry IS present, so the value schema runs and the retained humanizer renders
         * [MESSAGE_ITEM_ID_POSITIVE] with `received: nil`. [NotNull] fires for both — a nullable
         * property holds `null` either way — so `web/BookmarkExceptionHandler` distinguishes them by
         * asking the buffered request body whether the key is there, and this text is the one it
         * renders for the absent case alone.
         *
         * The retained humanizer renders `missing required key, received: nil` — the
         * `, received: <value>` suffix is appended from the rejected value at render time, so it
         * belongs to the exception handler (which recovers that value) rather than to a static
         * `message` attribute. Baseline-driven: confirm the exact rendered text against the captured
         * differential response and adjust it here, in one place.
         */
        const val MESSAGE_ITEM_ID_REQUIRED: String = "missing required key"

        /**
         * An **absent** `type` — the same map-level failure as [MESSAGE_ITEM_ID_REQUIRED], at the
         * sibling key. A `type` sent as an explicit `null` earns [MESSAGE_TYPE_INVALID] instead, for
         * the reason given there.
         */
        const val MESSAGE_TYPE_REQUIRED: String = "missing required key"

        /**
         * A `type` that is present but outside [ACCEPTED_TYPES] — for example `snippet`, which
         * belongs to the frontend's wider bookmark-type union but not to this endpoint, or the
         * miscased `Card`.
         *
         * Seeded to the shape the retained humanizer renders for an `:enum` schema, quoted
         * alternatives and all, again without the `, received: <value>` suffix the handler
         * appends. Baseline-driven, like the two above. Concatenated from the five constants so
         * the accepted vocabulary is still stated only once.
         *
         * It is also the text for a `type` sent as an explicit `null` — `received: nil` — because
         * the entry is present and the enum schema therefore runs, exactly as it does for a
         * non-member string. `web/BookmarkExceptionHandler` selects it over
         * [MESSAGE_TYPE_REQUIRED] by consulting the buffered request body.
         */
        const val MESSAGE_TYPE_INVALID: String = "should be either \"" + TYPE_CARD + "\", \"" +
            TYPE_DASHBOARD + "\", \"" + TYPE_COLLECTION + "\", \"" + TYPE_DOCUMENT + "\" or \"" +
            TYPE_EXPLORATION + "\""
    }
}
