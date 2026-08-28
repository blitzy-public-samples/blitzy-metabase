package metabase.bookmarks.web.dto

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull

/**
 * The whole `PUT /api/bookmark/ordering` request body.
 *
 * ## What this ports
 *
 * The retained endpoint declares its body parameter as a one-entry Malli map:
 *
 * ```
 * ;; src/metabase/bookmarks/api.clj:80-85
 * (api.macros/defendpoint :put "/ordering"
 *   "Sets the order of bookmarks for user."
 *   [_route-params
 *    _query-params
 *    {:keys [orderings]} :- [:map
 *                            [:orderings BookmarkOrderings]]]
 * ```
 *
 * The two remaining lines of that form (`:86-87`) hand the destructured `orderings` and the
 * caller's current-user id to `save-ordering!` and return `api/generic-204-no-content`. They are
 * described rather than quoted because the current-user id is read from an earmuffed dynamic var
 * whose alias-qualified spelling contains the digraph that opens a nested block comment, and this
 * documentation is a block comment.
 *
 * Two facts are read straight off that form. The `:orderings` entry carries **no**
 * `{:optional true}`, so it is **required** — a body without it is a 400 today. And the map schema
 * names exactly **one** entry, so this class carries exactly one wire member. `BookmarkOrderings`
 * itself is `[:sequential [:map [:type Models] [:item_id ms/PositiveInt]]]`
 * (`src/metabase/bookmarks/api.clj:19-23`), whose element is ported by [BookmarkOrderingDto].
 *
 * The committed OpenAPI artifact corroborates both independently: the schema under
 * `/api/bookmark/ordering` -> `put.requestBody.content["application/json"]` is
 * `{"type": "object", "required": ["orderings"], "properties": {"orderings": {"type": "array", …}}}`.
 * So does the fixed frontend consumer, which cannot be adapted because `frontend/` is out of scope:
 * `interface ReorderBookmarksRequest { orderings: BookmarkOrdering[] }`
 * (`frontend/src/metabase-types/api/bookmark.ts:55-57`), sent as the entire request body by the
 * mutation at `frontend/src/metabase/api/bookmark.ts:49-83`.
 *
 * ## Request shape only — there is no response to model
 *
 * The endpoint answers `api/generic-204-no-content`, which is `{:status 204, :body nil}`
 * (`src/metabase/api/common.clj:310-312`), and the retained tests assert the response body is
 * literally `nil` (`test/metabase/bookmarks/api_test.clj:149`, `:158`). This class is therefore
 * never serialized into a response and no response-side key-presence contract applies to it —
 * which is not licence to grow a member. One wire member is the contract.
 *
 * ## No partial-update semantics exist to model
 *
 * `save-ordering!` deletes **every** ordering row belonging to the caller and then inserts the
 * submitted list (`src/metabase/bookmarks/models/bookmark.clj:180-187`), so the payload is always
 * a *total* ordering. There is no merge flag, no mode, no patch shape and no per-element operation
 * to add: the retained implementation has no such concept, and inventing one here would be a new
 * public API rather than a port.
 *
 * ## Why [orderings] is nullable with a `null` default
 *
 * This is a deliberate validation mechanism, not laxity. The declared type is what decides *which
 * exception* an invalid body raises, and therefore which response body the caller sees. Each
 * alternative fails differently:
 *
 *  - `List<BookmarkOrderingDto> = emptyList()` — non-null with a non-null default — would bind a
 *    **missing** `orderings` key to an empty list, pass [NotNull] silently, and then delete every
 *    one of the caller's ordering rows and insert nothing. Malli 400s on a missing required key, so
 *    that is not merely a divergence: it is a *destructive* one, invisible to the caller.
 *  - `List<BookmarkOrderingDto>` — non-null with no default — turns a missing key into a
 *    `jackson-module-kotlin` instantiation failure, surfacing as `HttpMessageNotReadableException`:
 *    a different translation path with a different body, reached only by the "absent" case while
 *    an explicit `"orderings": null` still goes elsewhere. Two inputs, two bodies, for one Malli
 *    failure.
 *  - **Nullable with a `null` default** — what is implemented here — routes *both* "key absent" and
 *    `"orderings": null` through bean validation into `MethodArgumentNotValidException`, the single
 *    uniform path the exception handler already declares for this body (it handles that exception
 *    **and** `HttpMessageNotReadableException`, translating both into the Malli-shaped JSON 400
 *    whose body carries exactly the two top-level keys `errors` and `specific-errors`).
 *
 * Do not "simplify" this back to a non-null default: the first bullet is the reason, and its cost
 * is silent data loss for the caller. Because the declared type is nullable, [validatedOrderings]
 * exists so that no collaborator has to write `!!`.
 *
 * ## Measured retained baselines
 *
 * These are the responses the retained implementation actually emits for this endpoint, captured
 * from a running instance on H2 rather than reasoned about, because the error mapping is
 * implemented *from* the baselines. Every one is asserted against this class:
 *
 * | Request body | Retained response |
 * |---|---|
 * | `{"orderings":[]}` | **204**, empty body — the reason no `@NotEmpty` appears below |
 * | `{}` | 400, `specific-errors.orderings = ["missing required key, received: nil"]` |
 * | `{"orderings":null}` | 400, `specific-errors.orderings = ["invalid type, received: nil"]` |
 * | `{"orderings":{}}` | 400, `specific-errors.orderings = ["invalid type, received: {}"]` |
 * | `{"orderings":[],"bogus":1}` | **204** — an unknown top-level key is tolerated |
 * | `{"orderings":[{"type":"card","item_id":7,"extra":"x"}]}` | **204** — an unknown element key too |
 * | `{"orderings":[{"type":"card","item_id":"7"}]}` | **204** — a stringified `item_id` is coerced |
 * | `[]` | 400, ROOT envelope: `{"specific-errors": ["invalid type, received: []"], "errors": {}}` |
 * | `[{"type":"card","item_id":1}]` | 400, root envelope, `received: [{:type "card", :item_id 1}]` |
 * | `42` · `0` · `true` | 400, root envelope, `received:` carrying each verbatim |
 * | `"str"` · `""` | 400, root envelope retained-side; **not reproduced** — PARITY.md §10.16 |
 * | `null` · `false` | 400, the SAME envelope as `{}` — an absent `orderings` key |
 *
 * Two consequences for this class, both verified rather than assumed. First, the three tolerances
 * are already the behaviour of a Kotlin-module `ObjectMapper` binding this class — an unknown key
 * at either level is ignored and `"7"` and `7.0` both arrive as `7` — so **no**
 * `@JsonIgnoreProperties` and no coercion configuration is added here; adding either would imply
 * the default was wrong. Second, the top-level-non-object and wrong-JSON-type rows are binding
 * failures rather than validation failures, so they reach the `HttpMessageNotReadableException` arm of
 * the exception handler, which is why that arm exists.
 *
 * ## A top-level non-object body is refused at the ROOT, and `false` is not one of them
 *
 * The last four rows above are the whole of a rule that is easy to get half right, and it was half
 * right until QA Issue 1: a body that decodes successfully and is **not a JSON object** cannot bind to
 * this class at all, and the retained schema refuses it *as a whole* rather than reporting anything
 * about `orderings`. So `specific-errors` is a top-level JSON **array** of message strings and `errors`
 * is `{}` — a different JSON type at both keys from every other row in the table, which AAP §0.10.2
 * compares by direct equality. `web/BookmarkExceptionHandler.BookmarkValidationErrors.rootRefusalOf`
 * owns that answer and `BookmarkSpecificErrors` owns the two shapes; this class contributes nothing to
 * it beyond being the type the body failed to bind to, and needs no constraint and no annotation for
 * it.
 *
 * **JSON `null` and JSON `false` are deliberately NOT in that rule**, and the reason is a Clojure
 * truthiness detail nobody rediscovers by reading Kotlin. The retained body arm is
 * `(let [params (or params {})] …)` (`src/metabase/api/macros.clj:399-425`), and `false` is falsey in
 * Clojure — so a `false` body becomes `{}` and answers `missing required key, received: nil`, exactly
 * as `{}` does. `0` and `""` are **truthy** in Clojure and answer the root envelope. Measured on the
 * retained leg for all four; measured on BOTH legs and equal for `null`, `false` and `0`. A fix that
 * treated every non-object body as a root refusal would have broken the two that must not change,
 * which is why they are asserted as controls in `BookmarkControllerTest` and as differential rows.
 *
 * **The empty string is the one row of that table whose two legs are not equal, and the reason is
 * outside this module.** A top-level JSON string is decoded by `wrap-json-body` before the route map,
 * and `metabase.compat.RingTypes.requestBody` forwards a decoded `String` as its RAW characters rather
 * than re-encoding it — so `"str"` arrives as unparseable `str` and `""` arrives as zero bytes,
 * indistinguishable from a request with no body. The retained root envelope is therefore unreachable
 * for both, and `backend/bookmarks/PARITY.md` §10.16 records the measurement, the one-line fix in
 * `clojure-compat` and the two differential cases that pin both legs until it lands. A top-level
 * `1e400` diverges by the same seam's re-encode, which spells a non-finite double as the JSON string
 * `"Infinity"`; that one is PARITY.md §10.14's third row.
 *
 * **Absent and explicitly null are two different answers, and both are now reproduced.** The retained
 * implementation renders `missing required key` for an absent key and `invalid type` for one sent as
 * `null`, because Malli sees a missing entry in the first case and a value of the wrong type in the
 * second. A single [NotNull] violation cannot tell them apart — the bound instance holds `null`
 * either way — so this class publishes both texts, [MESSAGE_ORDERINGS_REQUIRED] and
 * [MESSAGE_ORDERINGS_INVALID_TYPE], and `web/BookmarkExceptionHandler` selects between them by
 * asking the BUFFERED REQUEST BODY whether the key is present: `servlet/HostServletRequest` publishes
 * the entity as a request attribute for exactly this, and the advice reads it on the error path only.
 * This was a recorded divergence until the current checkpoint and is now closed on both legs, with
 * the two cases asserted side by side so neither message can replace the other
 * (`backend/bookmarks/PARITY.md` §10.3).
 *
 * ## An empty array is valid — deliberately no `@NotEmpty`
 *
 * `[:sequential …]` accepts an empty sequence, and `save-ordering!` handles it exactly as it
 * handles any other list: the delete removes every ordering row and the insert writes none, which
 * is the documented way to clear a user's ordering. `@NotEmpty` or `@Size(min = 1)` is the
 * reflexive choice here and would reject `{"orderings": []}` — a body the retained implementation
 * answers with 204. That is a parity break, so neither constraint appears on [orderings], and the
 * empty-array case is asserted directly rather than left to inference.
 *
 * ## Order and multiplicity are the payload — this class must not touch either
 *
 * The repository derives the zero-based `ordering` column from **list position**, porting
 * `(map-indexed #(assoc %2 :user_id user-id :ordering %1))`
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`). Position *is* the data, and the retained
 * tests prove it: `bookmarks-ordering-test` submits `["dashboard" "card" "collection"]` and asserts
 * the subsequent `GET /api/bookmark` returns exactly that order, then submits
 * `["card" "collection" "dashboard"]` and asserts the new order — a re-ordering leg that no
 * accidental sort can survive (`test/metabase/bookmarks/api_test.clj:141-165`, with the document
 * and exploration legs at `:185-193` and `:224-232`). The frontend agrees: its optimistic cache
 * update indexes the submitted array by position (`frontend/src/metabase/api/bookmark.ts:57-76`).
 *
 * So [orderings] is a [List] — ordered and read-only — and never a `Set`, `Collection` or
 * `Iterable`. This class performs no sorting, no `distinct`, no comparator, no [Comparable]
 * implementation and no defensive copy: a duplicated `(type, item_id)` pair must reach the database
 * and be rejected by `unique_bookmark_user_id_type_item_id` exactly as it is today, rather than
 * being silently swallowed here. Note also that `save-ordering!` narrows each element with
 * `(select-keys % [:type :item_id])`, so an element key beyond those two is dropped rather than
 * rejected — element-level tolerance that belongs to [BookmarkOrderingDto], not here.
 *
 * ## Wire name pinned, on both use sites
 *
 * The wire name is stated explicitly rather than delegated to a global naming strategy, so this
 * class is correct whatever the mapper is configured with. It is applied at **two** targets on
 * purpose: `@param:` names the primary-constructor parameter, which is what the Kotlin creator
 * binds during deserialization, and `@get:` names the getter, which is what any reflective reader
 * sees. An un-targeted annotation would land on the parameter alone today and on the field as well
 * in a future Kotlin release — a silent change of meaning, and a compiler warning that becomes an
 * error under `-PbackendWarningsAsErrors=true`.
 *
 * Instances are immutable and hold nothing but the submitted list, so they are safe to share across
 * threads. Dispatch is synchronous on the caller's thread throughout — the acting principal lives
 * in a thread-local binding on the retained side — so nothing here suspends, schedules or defers.
 */
data class ReorderRequest(
    /**
     * The submitted total ordering, in submission order.
     *
     * Ports the `:orderings` entry of the body schema (`src/metabase/bookmarks/api.clj:84-85`) and
     * its `BookmarkOrderings` value schema (`:19-23`).
     *
     * Cascading into the elements is declared **once**, on the container's TYPE ARGUMENT:
     * `List<@Valid BookmarkOrderingDto>`. That is the form Jakarta Bean Validation defines for
     * cascading into the elements of a container, and it is the form Hibernate Validator wants —
     * `@Valid` on the container itself still cascades, but is deprecated, and the validator says so
     * on every run: `HV000271: Using @Valid on a container (java.util.List) is deprecated. You should
     * apply the annotation on the type argument(s). Affected element: orderings`.
     *
     * ### Why this needs a compiler argument, and where it is set
     *
     * The type-use form is invisible in Kotlin's default output. Kotlin emits JVM type annotations
     * only under `-Xemit-jvm-type-annotations`, so without it the field carried
     * `RuntimeVisibleAnnotations` for [NotNull] and [Valid] and **no** `RuntimeVisibleTypeAnnotations`
     * at all — measured with `javap -v`, not assumed — which is why this class previously declared
     * the cascade a second time as a container-level `@field:Valid` and why the validator was
     * reporting the deprecated form. `backend/bookmarks/build.gradle.kts` now sets that argument for
     * this module, and only for this module: this annotation is the sole type-use annotation site in
     * the whole `backend/` tree, so the argument's blast radius is exactly this line. With it, `javap`
     * shows `RuntimeVisibleTypeAnnotations` naming [Valid] at the type argument and
     * `RuntimeVisibleAnnotations` carrying [NotNull] alone.
     *
     * Do **not** re-add `@field:Valid` alongside it. The two forms describe the same cascade, so the
     * pair is not merely redundant — it is what the deprecation warning is about, and a second
     * declaration is a second chance for the `specific-errors` map of the 400 body to carry a doubled
     * entry. The effect is asserted from both ends instead: `BookmarkControllerTest` measures the
     * cascade through the production dispatch route (an element missing `item_id`, a `type` outside
     * the five, a fractional or over-`Long` `item_id`, and a multi-element body whose second element
     * is invalid are all 400s at the path `orderings[<index>].<member>`, reported once), and the same
     * class reads the emitted annotation attributes back through reflection, so neither the compiler
     * argument nor the placement of this annotation can change without a test failing.
     *
     * [NotNull] is required *in addition to* the cascade because a cascade over a `null` container
     * traverses nothing and reports nothing: without it, a body omitting `orderings` entirely — or
     * sending it as `null` — would validate. Its `message` is [MESSAGE_ORDERINGS_REQUIRED], the
     * text the retained implementation was measured emitting for the absent-key case; the
     * `, received: <value>` suffix is appended from the rejected value at render time and so
     * belongs to the exception handler rather than to a static attribute. The explicitly-null case
     * is the one divergence recorded above, and [MESSAGE_ORDERINGS_INVALID_TYPE] carries its text.
     */
    @param:JsonProperty(WIRE_NAME_ORDERINGS)
    @get:JsonProperty(WIRE_NAME_ORDERINGS)
    @field:NotNull(message = MESSAGE_ORDERINGS_REQUIRED)
    val orderings: List<@Valid BookmarkOrderingDto>? = null,
) {

    /**
     * [orderings] as a non-null list, in submission order.
     *
     * Valid only **after** bean validation has passed. It exists for a concrete coordination
     * reason: the service layer takes a non-null `List<BookmarkOrderingDto>`, so the controller
     * unwraps this object rather than passing it through, and it must be able to do so without
     * `!!`. The primary-constructor property keeps its own name, so either accessor compiles at a
     * call site.
     *
     * The list is returned as it was bound — same elements, same order, same multiplicity. No copy
     * is taken: the value is already a read-only [List] reference held by an immutable instance, and
     * copying it would add a place for iteration order to change.
     *
     * `@get:JsonIgnore` keeps this derived accessor off the wire. It is on the getter specifically,
     * because that is what a serializer discovers for a property with no backing field.
     *
     * @throws IllegalStateException if read on an instance whose `orderings` is still null, which
     *   can only happen if the instance never went through validation
     */
    @get:JsonIgnore
    val validatedOrderings: List<BookmarkOrderingDto>
        get() = checkNotNull(orderings) {
            "ReorderRequest.orderings is null: read validatedOrderings only after bean validation has passed"
        }

    companion object {

        /**
         * Wire name of [orderings]. Pinned explicitly rather than left to a naming strategy.
         *
         * The Kotlin property name and the wire name coincide for this member — unlike the
         * element DTO's `item_id` — and the constant is still stated, so the two use sites can
         * never drift apart from each other.
         */
        const val WIRE_NAME_ORDERINGS: String = "orderings"

        /**
         * The text for an **absent** `orderings` key — a *map-level* Malli failure, since the entry
         * carries no `{:optional true}` (`src/metabase/bookmarks/api.clj:84-85`), so the value
         * schema never runs for it.
         *
         * Measured: `{}` yields `specific-errors.orderings = ["missing required key, received:
         * nil"]`. The `, received: <value>` suffix is appended from the rejected value at render
         * time, so it belongs to the exception handler (which holds the constraint violation's
         * invalid value) rather than to a static `message` attribute. Deliberately the same text as
         * the element DTO's equivalent constants, because it is the same failure at a different
         * depth.
         */
        const val MESSAGE_ORDERINGS_REQUIRED: String = "missing required key"

        /**
         * The text for an `orderings` key that is **present with the wrong type** — explicitly
         * `null`, an object, a number, a string.
         *
         * Measured: `{"orderings":null}` yields `["invalid type, received: nil"]` and
         * `{"orderings":{}}` yields `["invalid type, received: {}"]`, so Malli treats a present-but-
         * wrong value as a type failure and reserves [MESSAGE_ORDERINGS_REQUIRED] for absence.
         *
         * Published here rather than in the handler because this class is where the wire contract
         * for this member is stated, and because the two texts have to be read side by side to be
         * used correctly. A [NotNull] violation cannot select between them — the bound instance is
         * `null` either way — so `web/BookmarkExceptionHandler` selects by asking the buffered
         * request body whether the key was present, and renders this text when it was. The
         * wrong-type-value cases that never reach validation at all — an object, a number, a string —
         * fail Jackson binding instead and are rendered by the same handler's
         * `HttpMessageNotReadableException` arm, from the same table, so the two arms cannot drift.
         */
        const val MESSAGE_ORDERINGS_INVALID_TYPE: String = "invalid type"
    }
}
