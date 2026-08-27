package metabase.bookmarks.web.dto

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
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
     * ### A FRACTIONAL number is rejected before validation; an INTEGRAL one written in
     * floating-point form is not
     *
     * `ms/PositiveInt` is `[:int ...]`, so `1.5` is not merely out of range for the retained
     * schema -- it is the wrong type, and the retained endpoint answers 400. No constraint on this
     * property can reproduce that, because Jackson's `ACCEPT_FLOAT_AS_INT` is enabled by default
     * and truncates `1.5` to `1` during binding: [Positive] would then be handed a `1` and pass it,
     * and the request would succeed while writing an ordering row for an item the caller never
     * named. `config/JacksonConfig.kt` therefore DISABLES that feature on the module's mapper, and
     * the failure arrives as an unreadable body that `web/BookmarkExceptionHandler.kt` maps to the
     * same 400 validation shape.
     *
     * Disabling the feature is necessary and, on its own, too broad: it rejects `1e3` and `1.0` as
     * well, and the retained pipeline ACCEPTS both. `[:int]`'s decoder runs before its validator --
     * `mt/json-transformer`'s `-number->long` (`malli/transform.cljc:99-103`) -- and turns any
     * number equal to its own `Math/round` into that `Long`, so `1e3` becomes `1000` and is stored
     * as `1000`. [RetainedItemIdDeserializer] reproduces exactly that one decoder for exactly this
     * property, which is why the mapper-wide feature can stay off: `1.5` still reaches
     * `web/BookmarkExceptionHandler.kt` as an unreadable body, through Jackson's own default `Long`
     * deserializer and with Jackson's own exception, path and value (QA P5-1).
     *
     * The constraints here remain the RANGE check and nothing more, and they are what reject the
     * decoded value where the retained `:min 1` rejects it: `-1e3` decodes to `-1000` and `0e0` to
     * `0`, both of which [Positive] refuses -- with the humanized value rendered from the DECODED
     * form, `received: -1000`, by the same rule (`web/BookmarkExceptionHandler.kt`'s
     * `PathContract.decodesInteger`).
     */
    @param:JsonProperty(WIRE_NAME_ITEM_ID)
    @param:JsonDeserialize(using = RetainedItemIdDeserializer::class)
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

        /**
         * Malli's `:int` decode of a JSON **number**, or `null` where it leaves the number alone.
         *
         * The retained pipeline decodes before it validates: `api.macros`' decode transformer
         * composes `mt/string-transformer` with `mt/json-transformer`
         * (`src/metabase/api/macros.clj:305-319`), and the JSON transformer's decoder for `:int` is
         *
         * ```clojure
         * ;; malli/transform.cljc:99-103, reached through the `:int -number->long` entry at :282
         * (defn -number->long [x]
         *   (cond
         *     (integer? x)                           x
         *     (and (number? x) (== x (math/round x))) (math/round x)
         *     :else                                  x))
         * ```
         *
         * So a `Double` equal to its own `Math/round` becomes that `Long`, and any other number is
         * handed to `[:int {:min 1}]` unchanged -- where it fails, because it is not an integer.
         * This function is that one `cond` arm and nothing else: `Math.round` first, then equality
         * of the rounded value's own `double` against the input, which is exactly what Clojure's
         * `==` compares once it widens the `Long` to a `double`.
         *
         * Three properties of that formulation are load-bearing, and each was measured against the
         * retained implementation rather than reasoned about (QA P5-1):
         *
         *  - **`Double`, never `BigDecimal`.** The retained decoder sees what Cheshire produced,
         *    and Cheshire yields a `Double` for every floating-point token, so
         *    `1.00000000000000001` has ALREADY lost its tail and decodes to `1`. Reading the token
         *    as a `BigDecimal` would see a fraction and reject it -- a 400 where the retained leg
         *    answers 204.
         *  - **`Math.round` saturates, and the equality is what catches it.** `1e19` rounds to
         *    `Long.MAX_VALUE`, whose `double` is `9.223372036854776E18` rather than `1.0E19`, so
         *    the equality fails and the value stays a number the validator refuses -- matching the
         *    retained `received: 1.0E19`. At exactly `9.223372036854776E18` the two ARE equal and
         *    both implementations coerce, so the boundary agrees on both sides of itself.
         *  - **Non-finite is not integral.** `Math.round(Double.NaN)` is `0` and
         *    `Math.round(Double.POSITIVE_INFINITY)` is `Long.MAX_VALUE`; neither survives the
         *    equality, but the explicit finiteness test states the intent rather than relying on
         *    that coincidence.
         *
         * @param value the number exactly as the request's JSON carried it.
         * @return the decoded `Long`, or `null` when the retained decoder would leave [value] a
         *   number -- which for this schema means the request is a 400.
         */
        internal fun decodedItemId(value: Double): Long? {
            if (!value.isFinite()) {
                return null
            }
            val rounded: Long = Math.round(value)
            return if (value == rounded.toDouble()) rounded else null
        }

        /**
         * Malli's `:int` decode of a JSON **string**, or `null` where it leaves the string alone.
         *
         * The other half of the composed decode transformer above: `mt/string-transformer` maps
         * `:int` to `-string->long`, which is `(Long/parseLong x)` with the exception swallowed and
         * the input returned unchanged (`malli/transform.cljc:60-71`, mapped at `:242`). Kotlin's
         * [String.toLongOrNull] accepts precisely what `Long.parseLong` accepts -- an optional
         * leading `+` or `-`, digits, and no surrounding whitespace -- which is the same
         * equivalence `web/BookmarkExceptionHandler.kt`'s `routeParameterValue` already relies on
         * for a route segment.
         *
         * Nothing in the module's BINDING path uses this: Jackson's own `Long` deserializer already
         * accepts a numeric string, and its acceptance rule is deliberately left alone. It exists
         * for the humanized `, received: …` clause, which must print `-5` for a submitted `"-5"`
         * because the retained humanizer prints the DECODED value -- measured, together with
         * `"0"` -> `0` and `"abc"` -> `"abc"`, against a running retained instance.
         *
         * @param value the string exactly as the request's JSON carried it.
         * @return the decoded `Long`, or `null` when `Long/parseLong` would have thrown and the
         *   retained decoder would therefore have left the string in place.
         */
        internal fun decodedItemId(value: String): Long? = value.toLongOrNull()
    }
}

/**
 * The one Malli decoder the module's mapper cannot express as a feature flag: `:int` over a JSON
 * floating-point token.
 *
 * ## Why a per-property deserializer, and not a mapper feature
 *
 * `DeserializationFeature.ACCEPT_FLOAT_AS_INT` is a single switch over two behaviours the retained
 * schema separates. Enabled, it TRUNCATES -- `1.5` becomes `1` and a 400 becomes a 204 that
 * persists a row for an item nobody named. Disabled, it rejects every floating-point token,
 * including the integral ones (`1e3`, `1.0`, `0.0000001e7`) that the retained `-number->long`
 * decoder accepts and stores as `1000` and `1`. Neither setting reproduces the retained contract, so
 * the feature stays DISABLED (`config/JacksonConfig.kt`) and this deserializer adds back the one
 * case it over-rejects -- for one property, in one schema, and for no other number anywhere in the
 * module.
 *
 * ## Everything except an integral float is handed to Jackson's own deserializer
 *
 * The single interesting branch is [JsonToken.VALUE_NUMBER_FLOAT] with an integral value. Every
 * other token -- an integer, a string, a boolean, an object, an array, a number beyond `Long` -- and
 * every float the decoder leaves alone go to `context.readValue(parser, Long::class.javaObjectType)`,
 * which resolves the DEFAULT `Long` deserializer for the BOXED type -- a type lookup does not see
 * this property's `@JsonDeserialize`, so there is no recursion -- and therefore produces the failure the
 * module produced before this class existed: the same `InvalidFormatException` or
 * `InputCoercionException` or `MismatchedInputException`, carrying the same reference path and the
 * same rejected value, which `web/BookmarkExceptionHandler.kt` then translates as it already did.
 * Measured against Jackson 3.1.5 for the whole matrix rather than assumed: `1.5` and `1e19` keep
 * their `InvalidFormatException` with values `1.5` and `1.0E19` at
 * `orderings[0].item_id`; `99999999999999999999` keeps its `InputCoercionException`; `"12"` is
 * still coerced to `12`; `"abc"` still fails with the string as its value; an explicit `null` still
 * binds as `null` and is still rejected by [NotNull].
 *
 * Reading the token as a `double` does not advance the parser, so the delegate re-reads the same
 * token and cannot observe that this class looked at it first.
 *
 * ## What it deliberately does NOT do
 *
 *  - **No range pre-screen.** A value beyond the 32-bit `integer` column is still rejected by the
 *    database, exactly as it is today ([BookmarkOrderingDto.itemId]).
 *  - **No sign or minimum check.** `-1e3` and `0e0` decode to `-1000` and `0` and are refused by
 *    [Positive], which is where the retained `:min 1` refuses them too. Rejecting them here would
 *    move the failure to a different translation path and change the response body.
 *  - **No change to how a STRING binds.** Jackson trims surrounding whitespace before
 *    `Long.parseLong` and the retained `-string->long` does not, so a submitted `" 12"` is accepted
 *    here and refused there. That is a divergence in the opposite direction, outside QA P5-1's
 *    contract, and closing it would change acceptance rather than restore it; it is recorded, not
 *    silently altered.
 *  - **No leniency for non-finite tokens.** `1e400` parses to an infinity, which is not integral, so
 *    it takes the delegate's rejection path and is rendered `##Inf` by the exception handler --
 *    matching the retained humanizer for a request whose bytes reach the module unchanged. Over the
 *    composed host stack those bytes do NOT reach the module unchanged, and that boundary is
 *    documented where it is measured (`BookmarkDifferentialResponseTest`).
 *
 * Stateless and immutable: Jackson caches one instance per property and calls it from the request
 * thread, and nothing here retains anything between calls.
 */
internal class RetainedItemIdDeserializer : ValueDeserializer<Long>() {

    /**
     * @param parser positioned on the `item_id` value token.
     * @param context the active deserialization context, used only to reach the default `Long`
     *   deserializer for every token this class does not itself decode.
     * @return the decoded id, or `null` for a JSON `null` -- which [NotNull] then rejects.
     */
    override fun deserialize(parser: JsonParser, context: DeserializationContext): Long? {
        if (parser.currentToken() == JsonToken.VALUE_NUMBER_FLOAT) {
            val decoded: Long? = BookmarkOrderingDto.decodedItemId(parser.doubleValue)
            if (decoded != null) {
                return decoded
            }
        }
        return context.readValue(parser, Long::class.javaObjectType)
    }
}
