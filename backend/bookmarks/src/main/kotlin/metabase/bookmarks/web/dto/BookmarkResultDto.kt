/*
 * ============================================================================
 *  BookmarkResultDto — the response element of `GET /api/bookmark`
 * ============================================================================
 *
 *  Ported from the closed Malli map `BookmarkResult` at
 *  `src/metabase/bookmarks/models/bookmark.clj:31-44`, which is the declared
 *  return element of `bookmarks-for-user` (`:- [:sequential BookmarkResult]`,
 *  same file, line 127). The producing pipeline is `normalize-bookmark-result`
 *  at lines 46-70 of that file, and `service/BookmarkResultNormalizer.kt` is
 *  the port of it — and the sole producer of this class.
 *
 *  THE KEY SET IS A FROZEN WIRE CONTRACT. `frontend/` is out of scope for this
 *  port, so `frontend/src/metabase-types/api/bookmark.ts:22-38` is a fixed
 *  consumer, and the Clojure unit test at
 *  `test/metabase/bookmarks/models/bookmark_test.clj:11-32` pins the shape to
 *  the character: a 14-key input row yields exactly five keys. Nine members are
 *  declared below, four of which disappear from the JSON when null. One extra
 *  member, or one renamed key, is a parity failure.
 *
 *  Three things are deliberately NOT members, each with its proof:
 *
 *    - `created_at`. The union query projects it
 *      (`bookmark.clj:131`) and the test fixture supplies it
 *      (`bookmark_test.clj:25`), but the terminal `select-keys` at
 *      `bookmark.clj:68-69` omits it and the expected five-key output at
 *      `bookmark_test.clj:27-31` does not contain it. `BookmarkRowDto` is the
 *      only response shape in this module that carries a timestamp.
 *    - `archived`. The subtle one. The fixture supplies
 *      `:report_dashboard.archived false` at `bookmark_test.clj:21` — a
 *      NON-nil value, so it survives the nil-removal at `bookmark.clj:50` and
 *      unqualifies to `:archived` — and it is still absent from the expected
 *      output, because `select-keys` drops it. It is a WHERE-clause input
 *      (`bookmark.clj:163-166`), never a response field.
 *    - Any raw id column: `card_id`, `dashboard_id`, `collection_id`,
 *      `document_id`, `exploration_id`. Those belong to `BookmarkRowDto`, the
 *      raw inserted row that `POST /api/bookmark/{model}/{id}` returns
 *      (`src/metabase/bookmarks/api.clj:58`). Note that the frontend's
 *      `Bookmark` interface does declare an optional `card_id`
 *      (`bookmark.ts:24`); that field is populated elsewhere in the frontend
 *      and is not part of this endpoint's contract. The closed Malli map is
 *      authoritative here, and it has no id column.
 *
 *  Seam position (AAP section 0.2.4): this file is a plain data carrier. It
 *  names no interop-facade type, no Spring type, no servlet type and no Exposed
 *  type, and it holds no reference of any kind — import, qualified name, local,
 *  signature or string literal — to the retained Clojure runtime. Its only
 *  imports are the two Jackson annotations, which come from the 2.x annotation
 *  package on purpose: Jackson 3's databind depends on annotations at that
 *  groupId, and the host's resolved copy of them is shared parent-first across
 *  the child-first module loader (AAP sections 0.4.4 and 0.6.2). The root
 *  build's bytecode constant-pool check and string-literal scan both cover this
 *  module.
 */
package metabase.bookmarks.web.dto

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * One bookmark as returned by `GET /api/bookmark`.
 *
 * Mirrors the closed Malli map `BookmarkResult`
 * (`src/metabase/bookmarks/models/bookmark.clj:35-44`, `[:map {:closed true} …]`)
 * member for member: four always-present entries and five `{:optional true}`
 * entries, declared here in the same order the Malli map declares them.
 *
 * ### Key absence is observable behaviour, not a serialization detail
 *
 * `normalize-bookmark-result` drops nil-valued entries before projecting
 * (`bookmark.clj:50`), so a bookmark whose joined row had no description simply
 * has no `description` key — the response never carries a JSON `null`. That is
 * asserted from both directions by the retained tests: presence with
 * `contains?` at `test/metabase/bookmarks/api_test.clj:28-31`, and absence by
 * the exact five-key expectation at
 * `test/metabase/bookmarks/models/bookmark_test.clj:27-31`. The five optional
 * members are therefore declared nullable and the class carries
 * [JsonInclude.Include.NON_NULL], while the four always-present members are
 * non-null Kotlin types and can never be dropped.
 *
 * `NON_NULL` is the exact setting, and the two neighbouring modes are both
 * wrong: `NON_DEFAULT` would drop a `false` [remoteSynced] and a zero
 * [itemId], and `NON_EMPTY` would additionally drop an empty string. Only a
 * genuine null is dropped here, so `false` survives — matching the retained
 * implementation, where a non-nil `false` passes the nil-removal untouched.
 *
 * The annotation duplicates what `config/JacksonConfig.kt` configures globally.
 * That redundancy is deliberate: it is the same setting, so it cannot conflict,
 * and it keeps this DTO self-describing rather than dependent on a mapper
 * configured elsewhere.
 *
 * ### Why every wire name carries two use-site targets
 *
 * Each member below is annotated `@param:JsonProperty` AND `@get:JsonProperty`
 * rather than with a bare `@JsonProperty`, and the reason is measured rather
 * than stylistic. A bare annotation on a constructor property binds to the
 * value parameter alone, so the renamed key survives only while a mapper can
 * link that parameter to the getter by implicit name — which is exactly what
 * `jackson-module-kotlin` contributes. Serializing this shape through a mapper
 * that does not register the Kotlin module emits `itemId` and `remoteSynced`
 * instead of `item_id` and `is_remote_synced`: nine silently renamed keys and a
 * broken contract. Annotating the getter fixes the serialized name outright,
 * annotating the parameter fixes constructor binding, and together they make
 * the shape correct under any mapper. Kotlin 2.3.20 also warns on the bare form
 * (the default use-site target is scheduled to change), so the explicit targets
 * keep this file clean under `allWarningsAsErrors`.
 *
 * `@all:JsonProperty` would say the same thing once instead of twice, but in
 * Kotlin 2.3.20 it is still experimental and requires the
 * `-Xannotation-target-all` compiler argument, which `backend/build.gradle.kts`
 * deliberately does not set. Revisit when that target is stable.
 *
 * ### This class computes nothing
 *
 * No `init` block, no computed property, no default beyond the five nulls, no
 * validation. `service/BookmarkResultNormalizer.kt` performs every step of
 * `normalize-bookmark-result` — the nil removal, the type-shadowing dissocs
 * (`bookmark.clj:51-62`), the key unqualification (`bookmark.clj:27-29,63`) and
 * the construction of the compound [id] (`bookmark.clj:64`) — and hands the
 * finished values here. Response DTOs are also never request-validated, so no
 * `jakarta.validation` constraint belongs on this class.
 *
 * @see BookmarkRowDto for the raw inserted row returned by
 *   `POST /api/bookmark/{model}/{id}`, which is a different shape.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class BookmarkResultDto(

    /**
     * Compound identifier, `"<type>-<item_id>"` — for example `"dashboard-853"`
     * (`bookmark.clj:36`; built at `bookmark.clj:64`; asserted at
     * `bookmark_test.clj:31`).
     *
     * A string rather than a number, and deliberately NOT the bookmark row's
     * surrogate key: the docstring at `bookmark.clj:32-34` records that a
     * bookmark is a `(model, model-id)` tuple spread over five tables, so the
     * per-table `id` is not unique among bookmarks and is unusable as an API
     * identifier. The frontend types it as `BookmarkId = string`
     * (`bookmark.ts:20,26`) and relies on it for entity loading.
     *
     * Supplied by the normalizer, never computed here. Within any one response
     * element this value always equals `"<type>-" + item_id` of that same
     * element, which is how AAP section 0.10.2 asserts it — relationally,
     * against the object's own [itemId], never across differential legs.
     */
    @param:JsonProperty("id")
    @get:JsonProperty("id")
    val id: String,

    /**
     * The bookmarked model, lowercase: one of `card`, `collection`,
     * `dashboard`, `document` or `exploration` (`bookmark.clj:37`, matching the
     * five-member `Models` enum at `src/metabase/bookmarks/api.clj:14-17`).
     *
     * A `String`, not a Kotlin enum. The value originates as a SQL string
     * literal in each branch of the union query and flows through the normalizer
     * untouched; responses are not schema-validated on the way out, so an enum
     * would buy nothing and would risk an uppercase constant name reaching the
     * wire. The uppercase target enum used on the interop facade is a
     * request-side vocabulary and has no place in a response body.
     *
     * Asserted directly by `api_test.clj:30-31` (the key is present),
     * `:38-39`, `:42-45` and `:48-51` (the exact set of types returned), and
     * `:154-156` and `:163-165` (that ordering reorders these values).
     */
    @param:JsonProperty("type")
    @get:JsonProperty("type")
    val type: String,

    /**
     * Id of the bookmarked item itself — the card, dashboard, collection,
     * document or exploration id (`bookmark.clj:38`, `ms/PositiveInt`, which is
     * `[:int {:min 1}]` per `src/metabase/util/malli/schema.clj:138-144`).
     *
     * Serialized as a JSON number, never a string; the frontend types it
     * `item_id: number` (`bookmark.ts:27`). `Long` keeps this consistent with
     * the module's other id signatures, and `Int` and `Long` render identically
     * as an unsuffixed JSON integer, so the choice is wire-neutral.
     *
     * Passed through exactly as read from the database — never renumbered,
     * padded or reformatted — because AAP section 0.10.2 compares it
     * relationally against each leg's own fixture ids. Asserted at
     * `bookmark_test.clj:27`, `api_test.clj:59-60`, `:78`, `:180` and `:219`.
     */
    @param:JsonProperty("item_id")
    @get:JsonProperty("item_id")
    val itemId: Long,

    /**
     * Display name of the bookmarked item (`bookmark.clj:39`,
     * `ms/NonBlankString`).
     *
     * Taken verbatim from whichever joined table owns the row — the shadowing
     * dissocs at `bookmark.clj:51-62` are what guarantee that a dashboard
     * bookmark reports the dashboard's name and not a joined collection's.
     * Never trimmed, defaulted or substituted here. Asserted at
     * `bookmark_test.clj:28`, `api_test.clj:124`, `:179` and `:218`.
     */
    @param:JsonProperty("name")
    @get:JsonProperty("name")
    val name: String,

    /**
     * Collection authority level, present only for a collection bookmark and
     * only when the collection sets one (`bookmark.clj:40`,
     * `[:maybe :string]`; projected from `collection.authority_level` at
     * `bookmark.clj:143`).
     *
     * Nullable, and dropped from the JSON when null. Passed through verbatim as
     * a string; the frontend types it `authority_level?: string`
     * (`bookmark.ts:23`).
     */
    @param:JsonProperty("authority_level")
    @get:JsonProperty("authority_level")
    val authorityLevel: String? = null,

    /**
     * Whether a bookmarked collection is remote-synced (`bookmark.clj:41`,
     * projected from `collection.is_remote_synced` at `bookmark.clj:144`).
     *
     * Note the Malli entry is plain `:boolean`, not `[:maybe :boolean]`: when
     * the key is present the value is `true` or `false` and never JSON `null`.
     * Nullability here models key ABSENCE — for a card, dashboard, document or
     * exploration bookmark the column joins to nothing, the nil-removal at
     * `bookmark.clj:50` discards it, and the key does not appear at all.
     * A `false` value, being non-nil, survives that removal and MUST still
     * serialize as `false`; see the note on `NON_NULL` in the class
     * documentation. `api_test.clj:123-126` asserts the `true` case with
     * `true?`, which a dropped or stringified value would fail.
     *
     * The Kotlin property name deliberately omits the `is` prefix that the wire
     * name carries. Kotlin names the getter of an `is`-prefixed property after
     * the property itself rather than adding `get`, and Jackson strips that
     * prefix again when it infers an implicit name — so `isRemoteSynced` would
     * give the getter and the backing field two different implicit names, and a
     * property that splits in two is a property that can emit a second,
     * unwanted key. The explicit `@get:` target on every member already
     * forecloses that (measured: an `is`-prefixed member annotated on the getter
     * serializes correctly), so this naming is defence in depth — it keeps field,
     * getter and constructor parameter on one implicit name even if a later edit
     * were to drop an annotation. The wire name is fixed by [JsonProperty]
     * below and does not depend on the Kotlin name at all.
     */
    @param:JsonProperty("is_remote_synced")
    @get:JsonProperty("is_remote_synced")
    val remoteSynced: Boolean? = null,

    /**
     * Card type, present only for a card bookmark: `question`, `model` or
     * `metric` (`bookmark.clj:42`, `::queries.schema/card-type`, which resolves
     * through `src/metabase/queries/schema.clj:19-20` to the `card-types` set
     * `#{:question :model :metric}` at
     * `src/metabase/lib/schema/metadata.cljc:578-580`). It is projected from the
     * physical `card.type` column under the `card_type` alias
     * (`bookmark.clj:135`), so it always reflects the card's CURRENT type.
     *
     * A plain lowercase `String`, and this is the trap worth stating twice: the
     * retained normalizer keywordizes the value (`bookmark.clj:65-66`) and the
     * Clojure JSON encoder writes a keyword as its bare name, so the wire value
     * is `"question"` — never `":question"`. `api_test.clj:84` and `:86` assert
     * exactly `"question"` and then `"model"` after the card is turned into a
     * model.
     *
     * Not a Kotlin enum: a `metric` value must pass through unharmed, and on a
     * response path with no outbound validation an unrecognised value must be
     * forwarded rather than throw.
     */
    @param:JsonProperty("card_type")
    @get:JsonProperty("card_type")
    val cardType: String? = null,

    /**
     * Description of the bookmarked item, for the item types that have one
     * (`bookmark.clj:43`, `[:maybe :string]`; projected for cards, dashboards,
     * collections and explorations at `bookmark.clj:137,140,145,150`).
     *
     * Nullable and dropped when null, which is why the five-key expectation at
     * `bookmark_test.clj:27-31` includes `description` — the fixture's
     * dashboard supplies one — while the nil `report_card.description` in the
     * same fixture contributes nothing.
     */
    @param:JsonProperty("description")
    @get:JsonProperty("description")
    val description: String? = null,

    /**
     * Visualization display of a bookmarked card, such as `"area"`
     * (`bookmark.clj:44`, `[:maybe :string]`; projected from `card.display` at
     * `bookmark.clj:136`).
     *
     * Nullable and dropped when null. `api_test.clj:28-29` asserts with
     * `contains?` that a card bookmark carries this key, so a card created with
     * a display must not lose it.
     */
    @param:JsonProperty("display")
    @get:JsonProperty("display")
    val display: String? = null,
)
