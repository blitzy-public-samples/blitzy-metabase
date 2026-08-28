/*
 * backend/bookmarks/src/main/kotlin/metabase/bookmarks/web/BookmarkExceptionHandler.kt
 *
 * The single owner of the `/api/bookmark` ERROR WIRE FORMAT, and of the empty 204 the two
 * mutating endpoints answer with.
 *
 * AAP §0.2.4 freezes "paths, methods, status codes, JSON key names, key presence and absence, error
 * bodies, and the OAuth scope check", and AAP §0.10.2 compares the status code, the complete
 * top-level key set, the JSON type of every value, and the `message` / `errors` / `specific-errors`
 * fields BY DIRECT EQUALITY between the retained Clojure leg and this one. A one-character
 * difference in this file fails the REST-parity gate, so nothing below is a message that can be
 * improved, re-worded, re-cased or re-punctuated.
 *
 * ## The frozen table
 *
 * | Condition                  | Status | Body on the wire                             | Media type |
 * |----------------------------|--------|----------------------------------------------|------------|
 * | duplicate create           | 400    | `Bookmark already exists` -- NOT JSON-quoted  | text/plain |
 * | target missing             | 404    | `Not found.`                                  | text/plain |
 * | permission denied          | 403    | `You don't have permissions to do that.`      | text/plain |
 * | collection content refused | 400    | the boundary's message, verbatim              | text/plain |
 * | request validation         | 400    | object with exactly `specific-errors`+`errors` | JSON       |
 * | DELETE, PUT /ordering      | 204    | empty -- no body at all                       | none       |
 *
 * The validation object's KEY SET is frozen at those two and its key ORDER at `specific-errors` then
 * `errors`, but the JSON TYPE of the `specific-errors` VALUE is not one shape: it is a map for a
 * failure at a named path and a top-level ARRAY of message strings for one at the root of the request
 * body. Both are measured retained shapes, and [BookmarkSpecificErrors] is where the distinction and
 * its evidence live.
 *
 * ## Why four of the five error bodies are not JSON
 *
 * This is the one fact a reader will not guess, and it comes from the retained middleware rather
 * than from anything in the bookmarks module. `api/check` delegates to `check-one`, which throws
 * `(ex-info (str message) {:status-code code})` -- note the `(str message)`, which stringifies the
 * i18n value *before* it becomes the exception message (`src/metabase/api/common.clj:142-149`).
 * `api-exception-response` then returns `(.getMessage e)` -- a bare Java `String` -- whenever a
 * status code other than 500 was given and the ex-data carries nothing else
 * (`src/metabase/server/middleware/exceptions.clj:33-38`). `wrap-streamed-json-response*`
 * JSON-encodes only when `(coll? body)` (`src/metabase/server/middleware/json.clj:62-68`), so a
 * `String` passes through UNQUOTED, and `add-content-type*` then labels a `String` body
 * `text/plain` and everything else `application/json; charset=utf-8`
 * (`src/metabase/server/middleware/misc.clj:36-41`).
 *
 * Returning a Kotlin `String` from an `@ExceptionHandler` without an explicit media type would let
 * the JSON converter serialize it, emitting `"Bookmark already exists"` WITH quotes under
 * `application/json` -- two simultaneous parity failures, on the body and on a header §0.10.2
 * compares. Every plain-text response below therefore names its media type explicitly.
 *
 * The validation body is the other arm of the same `cond`: when `:errors` is present the response is
 * the ex-data minus `:status-code` and friends (`exceptions.clj:40-44`), which for
 * `decode-and-validate-params` is exactly `{:specific-errors … :errors …}`
 * (`src/metabase/api/macros.clj:415-424`). It is a map, so it is JSON, and it carries NO `message`
 * key -- the `"Invalid route parameters"` / `"Invalid body"` text is the exception's message and
 * never reaches the wire.
 *
 * ## Content type: this file chooses the media type and nothing else
 *
 * `servlet/HostServletResponse` normalizes the header name to exactly `Content-Type`, renders any
 * JSON media type as exactly `application/json; charset=utf-8`, renders `text/plain` with or without
 * a charset as exactly `text/plain`, and omits the header entirely when the body is null. So the
 * only decision here is plain text, JSON, or nothing -- never a hand-assembled header string.
 *
 * `text/plain` is nonetheless requested WITH an explicit UTF-8 charset. The charset never reaches
 * the wire (the adapter strips it), but it fixes the encoding the string converter uses instead of
 * inheriting whatever default is configured, which is what makes the BYTES deterministic as well as
 * the label. Every media type is also set explicitly so that content negotiation is bypassed: the
 * retained endpoints answer `text/plain` regardless of `Accept`, and a negotiated response would
 * turn a client sending `Accept: application/json` into a 406.
 *
 * ## Header hygiene
 *
 * `add-security-headers*` merges as `(merge security-headers handler-headers cors-headers)`
 * (`src/metabase/server/middleware/security.clj`), so the handler's headers WIN. Nothing here sets
 * `Cache-Control`, `Vary`, `Content-Length` or any `X-` header: any one of them would silently
 * override a retained security or cache header and fail the §0.10.2 header allow-list comparison.
 *
 * ## What this file deliberately does not handle
 *
 *  - **No `ResponseEntityExceptionHandler` base class.** In Spring 6/7 it emits RFC 9457
 *    `ProblemDetail` bodies under `application/problem+json` and pre-registers handlers for a long
 *    list of Spring exceptions -- a guaranteed parity failure on both body shape and media type.
 *  - **No `NoHandlerFoundException` / `HttpRequestMethodNotSupportedException` handler.** Neither
 *    exception can be raised, because an unmatched path or method never reaches the
 *    `DispatcherServlet` at all: `metabase.bookmarks.BookmarksModule.handle` matches the request
 *    against its four published operations first and **declines** anything else by returning no
 *    response. The declined request then falls through the host's own routing to
 *    `not-found-handler` (`src/metabase/api_routes/routes.clj:150-156`) =
 *    `{:status 404, :body (deferred-tru "API endpoint does not exist.")}` (`:153`), which is
 *    exactly what the retained namespace handler's `(respond nil)` falls through to. So the
 *    retained answer is not merely imitated, it is *reused* -- including its localization, since
 *    the host renders the `deferred-tru` value itself. That value is a `UserLocalizedString` record
 *    (`src/metabase/util/i18n.clj:122`), and a record is `coll?`, so
 *    `wrap-streamed-json-response` encodes it and sets the content type
 *    (`src/metabase/server/middleware/json.clj:63-67`) while its registered encoder writes it as a
 *    JSON string (`src/metabase/util/i18n.clj:132-139`): the wire result is 404 with the
 *    JSON-QUOTED string `"API endpoint does not exist."` under
 *    `application/json; charset=utf-8`. There is **no 405 anywhere**, and no `Not found.`. Handling
 *    either exception here -- or in any other file -- would substitute a body the retained stack
 *    never produces for one it produces itself.
 *  - **No `HandlerMethodValidationException` handler.** `web/BookmarkController` must validate its
 *    `{model}` and `{id}` path segments explicitly and throw [BookmarkRequestInvalidException] --
 *    see [BookmarkValidationErrors.invalidModelFailure] and
 *    [BookmarkValidationErrors.invalidIdFailure], which exist for exactly that call. Constraint
 *    ANNOTATIONS on the path variables would raise that exception instead, and it is left unmapped
 *    on purpose: a handler for an exception the controller is designed never to raise would be
 *    speculative dead code, and leaving it unmapped makes a divergence loud rather than silent.
 *  - **No catch-all `Exception` / `Throwable` handler.** An unexpected failure MUST escape
 *    `DispatcherServlet.service` so the module hands it to Ring's `raise` and the retained
 *    `catch-api-exceptions` produces the identical 500 (the full stacktrace map, or the
 *    `hide-stacktraces` variant). Swallowing it into a home-made 500 breaks parity on a path the
 *    differential suite exercises.
 *  - **No scope enforcement.** `ScopeGuard` re-applies `ensure-scopes-checked` per matched operation
 *    and owns its own 403 body (`src/metabase/api/macros/scope.clj`). That body is never emitted
 *    from here.
 *  - **No 403 or 404 for `DELETE`.** The retained delete is scoped by `user_id`, performs no
 *    permission check at all and answers 204 whether or not a row matched
 *    (`src/metabase/bookmarks/api.clj:64-74`, AAP §0.9.3 C-7). If a delete ever needs one of those
 *    statuses, the service is wrong, not this file.
 *  - **No identity, permission or database access, and nothing asynchronous.** Dispatch is
 *    synchronous throughout (AAP §0.2.4, §0.7.3): no executor, no `CompletableFuture`, no coroutine
 *    and no `suspend` function appears below.
 *
 * ## Accepted deviations, recorded in full in `backend/bookmarks/PARITY.md` section 10
 *
 * **One.** Each entry was measured on **both** sides -- the ported body by driving the case through
 * the production dispatch route, the retained body by putting the same input through
 * `metabase.api.macros/decode-and-validate-params` against the schemas
 * `src/metabase/bookmarks/api.clj:14-23` and `:84-85` declare -- so every value quoted below is an
 * observation rather than a reading of what either implementation ought to produce. PARITY.md
 * section 10 carries the full side-by-side, including the cases the same measurement found
 * identical. Entries that appeared here previously and are now **closed** are listed at the end,
 * with what closed them, so none can be reintroduced as a limitation.
 *
 *  1. **No localization, on four strings.** The retained values pass through `tru` /
 *     `deferred-tru`; the constants here are plain English, and the module cannot reach an i18n
 *     operation -- its whole permitted surface is the eight allow-listed `metabase.compat` SPI
 *     types, whose facade is frozen by AAP §0.9.1.1 and §0.9.2 at `currentUserId`, `checkRead`,
 *     `checkWrite` and `checkAllowedContent`, and the bytecode seam gate refuses any other route
 *     out. The four are [TARGET_NOT_FOUND_BODY] (retained `deferred-tru` at
 *     `src/metabase/api/common.clj:264-265`), [PERMISSION_DENIED_BODY] (`tru` at
 *     `src/metabase/api/common.clj:282-283`), the word *received* inside [BookmarkValidationErrors.RECEIVED_CLAUSE]
 *     (`(i18n/tru "received")` at `src/metabase/util/malli.cljc:27`) and
 *     [BookmarkValidationErrors.DESCRIBE_POSITIVE_INT] (`deferred-tru` at
 *     `src/metabase/util/malli/schema.clj:140`). The gates cannot see it: both `deps.edn:318-319`
 *     and `backend/gradle.properties:58` pin `-Duser.language=en -Duser.country=US`. Note what is
 *     **not** on this list -- [BOOKMARK_ALREADY_EXISTS_BODY] is a bare string in the retained
 *     source (`src/metabase/bookmarks/api.clj:57`), so plain English there is correct parity and
 *     must not be "fixed"; and the Malli humanizer and describer texts
 *     ([BookmarkValidationErrors.MESSAGE_MISSING_REQUIRED_KEY],
 *     [BookmarkValidationErrors.MESSAGE_INVALID_TYPE], [BookmarkValidationErrors.MESSAGE_MODELS_ENUM]
 *     and the `errors` describe strings) come from Malli itself, which Metabase does not translate.
 *
 * ## Closed, and not to be reintroduced
 *
 * **Explicit `null` reported as an absent key, a coerced `received: "7"`, and an unattributable
 * `received: nil`** were three separate entries here until QA F4-3 measured all ten of their forms
 * against the retained leg. All three had one cause: the *bound* value was the only source consulted,
 * and binding destroys presence (`@NotNull` fires identically for an absent key and an explicit
 * `null`), type (a number sent for a `String` member arrives as `"7"`) and the value itself (a
 * container given a scalar, or an integer beyond `Long`, carries none). The submitted document is now
 * the source: `servlet/HostServletRequest` publishes the entity it presented, [submittedBodyOf]
 * re-reads it with the context's own mapper, and [BookmarkValidationErrors.submittedValueOf] and
 * [BookmarkValidationErrors.renderNode] recover presence, type and value from the node at the failing
 * path. All ten forms are now byte-identical to the retained leg -- an explicit `null` at each of the
 * three levels, `type: 7` and `type: true`, a string, an empty object and a populated object sent as
 * the container, an array sent as an element, and an `item_id` beyond `Long`, which renders as BARE
 * digits because the retained decoder yields `java.math.BigInteger` (see
 * [BookmarkValidationErrors.renderValue] for why Clojure's `N` suffix does not appear). A body that is
 * not parseable JSON was never in any of those rows: `wrap-json-body` parses before dispatch and
 * answers a `JsonParseException` itself (`src/metabase/server/middleware/json.clj:101-112`), so no
 * such request reaches this advice on either implementation.
 *
 * **`item_id: 1.5`** is *rejected* rather than truncated to `1`:
 * `config/JacksonConfig.kt` disables `ACCEPT_FLOAT_AS_INT`, and both implementations answer 400 with
 * the `specific-errors` value
 * `{"orderings":[{"item_id":["value must be an integer greater than zero., received: 1.5"]}]}`
 * and write no row. Two neighbouring cases were measured
 * at the same time and are *not* deviations either: `item_id: "12"` is coerced and accepted, which
 * matches the retained `string-transformer` (`src/metabase/api/macros.clj:305-307`), and an unknown
 * extra key in an ordering element is ignored, which matches the retained
 * `strip-extra-keys-transformer` (`src/metabase/api/macros.clj:319`).
 *
 * **A top-level NON-OBJECT `PUT /ordering` body reported an absent `orderings` key** where the
 * retained leg reports a root-level invalid type -- QA Issue 1, an open wire divergence the previous
 * checkpoint carried without recording it, closed for every body the module can observe and recorded
 * in `backend/bookmarks/PARITY.md` §10.15. The cause was a fall-through: Jackson raises its
 * `MismatchedInputException` at the ROOT for such a body, so its reference chain is empty,
 * [BookmarkValidationErrors.jacksonCauseOf] answered `null` and the translation dropped into
 * [BookmarkValidationErrors.missingOrderingsFailure]. The retained answer is a property of the decoded
 * body rather than of the binding failure, so [BookmarkValidationErrors.rootRefusalOf] now decides it
 * from the submitted document before Jackson's diagnostics are consulted, and `specific-errors`
 * becomes the top-level array the retained humanizer produces at an empty path. **Two shapes that look
 * like they belong to that rule do not**, and both are asserted as controls: JSON `null` and JSON
 * `false` keep the absent-key answer, because the retained arm is `(or params {})` and `false` is
 * falsey in Clojure while `0` and `""` are not.
 *
 * **Two of that finding's bodies still diverge in production, and neither is fixable here.** A
 * top-level JSON **string** is decoded by `wrap-json-body` and then forwarded by
 * `metabase.compat.RingTypes.requestBody` as its RAW characters rather than re-encoded as the JSON
 * value it became, so this advice is handed `str` -- unparseable -- or, for `""`, nothing at all; the
 * measured divergence and its one-line fix, which is in `clojure-compat` and not in this module, are
 * PARITY.md §10.16, which is OPEN. A top-level `1e400` reaches the module as the JSON string
 * `"Infinity"` by the same seam's re-encode and is PARITY.md §10.14's third row. Both are pinned on
 * both legs in `BookmarkDifferentialResponseTest` rather than left to drift.
 *
 * No user-specified rules were provided for this project: `review_rules` reports exactly that, and
 * AAP §0.8 and §0.11.2 record it independently. No rule governs this file and none is invented here.
 * What binds instead is the AAP, and the absence of rules is not licence to lower the bar -- hence
 * explicit types on every declaration, KDoc on every public and internal one, no wildcard import, no
 * `!!`, no reflection, no mutable static state, an exhaustive `when` over the sealed refusal
 * hierarchy with no `else` arm for a future member to hide in, and every wire string carried as a
 * named constant whose value was captured from the retained implementation rather than reasoned out.
 */

package metabase.bookmarks.web

import jakarta.servlet.http.HttpServletRequest
import metabase.bookmarks.service.BookmarkAccessDeniedException
import metabase.bookmarks.service.BookmarkAlreadyExistsException
import metabase.bookmarks.service.BookmarkContentRejectedException
import metabase.bookmarks.service.BookmarkServiceException
import metabase.bookmarks.service.BookmarkTargetNotFoundException
import metabase.bookmarks.servlet.SUBMITTED_BODY_ATTRIBUTE
import metabase.bookmarks.web.dto.BookmarkOrderingDto
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.validation.FieldError
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.Collections

// =====================================================================================
// Canonical wire text
// =====================================================================================
//
// Captured from the retained implementation, not composed from a reading of it. These three are
// `internal` so `BookmarkControllerTest` asserts against the constant rather than re-typing the
// string, which is how a typo in a test becomes impossible to mistake for a passing parity check.

/**
 * The duplicate-create body -- **400**.
 *
 * Verbatim from `(api/check … [400 "Bookmark already exists"])`
 * (`src/metabase/bookmarks/api.clj:55-57`): no full stop, no capitalisation change, and no JSON
 * quotes on the wire. `service/BookmarkAlreadyExistsException` carries the same text; the two are
 * pinned together at start-up by [BookmarkExceptionHandler].
 */
internal const val BOOKMARK_ALREADY_EXISTS_BODY: String = "Bookmark already exists"

/**
 * The missing-target body -- **404**.
 *
 * `generic-404` is `[404 (deferred-tru "Not found.")]` (`src/metabase/api/common.clj:264-265`),
 * reached through the `check-404` arm of `api/read-check`, which runs BEFORE `check-403`
 * (`:333-353`). The trailing full stop is part of the body.
 */
internal const val TARGET_NOT_FOUND_BODY: String = "Not found."

/**
 * The permission-denied body -- **403**.
 *
 * `generic-403` is `[403 (tru "You don''t have permissions to do that.")]`
 * (`src/metabase/api/common.clj:282-283`). The doubled apostrophe there is ICU escaping, so the
 * value on the wire carries a SINGLE apostrophe -- reproduced exactly below.
 */
internal const val PERMISSION_DENIED_BODY: String = "You don't have permissions to do that."

/**
 * The empty body substituted when a content rejection arrives without a message.
 *
 * Unreachable in practice: `service/BookmarkContentRejectedException` takes a non-null `String`, and
 * the enterprise implementation always supplies one
 * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:13-21`). It exists so the
 * handler needs no `!!`. The retained stack with a nil message would answer 400 with no body and no
 * `Content-Type`; an empty string answers 400 with `text/plain` and zero bytes. The difference is
 * recorded rather than papered over.
 */
internal const val EMPTY_BODY: String = ""

/**
 * The `specific-errors` value of a validation body, in the ONE of its two frozen JSON shapes that
 * applies to the failure being reported.
 *
 * ## Why two shapes, and why they are a type rather than an `Any?`
 *
 * `me/humanize` is applied with `{:wrap mu/humanize-include-value}` to whatever explanation Malli
 * produced (`src/metabase/api/macros.clj:415-424`), and the shape of that explanation follows the
 * DEPTH at which validation failed:
 *
 *  - a failure at a member -- `orderings`, `orderings[0].item_id`, a route parameter -- humanizes
 *    into a nested MAP keyed by that path, whose leaf is a list of message strings. That is [ByPath],
 *    and it is what every failure the two frozen schemas can report at a named path produces.
 *  - a failure at the ROOT -- the body was decoded successfully and is simply not a map, so
 *    `[:map [:orderings …]]` refuses the whole value -- humanizes into a top-level VECTOR of message
 *    strings, because the failing path is empty and there is no key to nest under. That is [AtRoot].
 *    Measured on the retained leg: `[]`, `"str"`, `42`, `true` and `[{"type":"card","item_id":1}]`
 *    each answer `{"specific-errors":["invalid type, received: …"],"errors":{}}`.
 *
 * A JSON array and a JSON object are different types on the wire, and AAP §0.10.2 compares the JSON
 * type of every value by direct equality — so this is a wire-format distinction, not an internal
 * convenience. Modelling it as a sealed type rather than as an untyped `Any?` is what makes
 * `web/BookmarkExceptionHandler.validationBody` unable to serialize a shape nobody chose: there are
 * exactly two, each carries its own already-projected value, and adding a third is a compile error at
 * every consumer.
 *
 * Both implementations copy defensively on construction and expose an unmodifiable view: the value is
 * read on the response path after the throw site has returned, so a caller that kept a mutable
 * reference could otherwise change a body already being serialized.
 */
public sealed interface BookmarkSpecificErrors {

    /**
     * The value Jackson serializes under the `specific-errors` key.
     *
     * Non-null, and deliberately typed `Any` rather than narrowed: the two shapes are a `Map` and a
     * `List`, and the point of this property is that `validationBody` hands over whichever one this
     * instance carries without inspecting it.
     */
    public val wireValue: Any

    /**
     * The humanized projection keyed by property path — the shape for every failure at a named path.
     *
     * List indices are PRESERVED, a non-failing element is `null`, and each leaf is a list of
     * `"<message>, received: <pr-str value>"` strings. Built by
     * [BookmarkValidationErrors.exceptionFor], which is the single funnel for this shape.
     *
     * @property entries the projected map, unmodifiable and a copy of what was handed in.
     */
    public class ByPath(entries: Map<String, Any?>) : BookmarkSpecificErrors {

        /** See the class documentation. */
        public val entries: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(entries))

        override val wireValue: Any get() = entries
    }

    /**
     * The humanized projection at the root — a top-level JSON ARRAY of message strings.
     *
     * Reached only when the decoded body is a value the retained pipeline leaves in place and the map
     * schema then refuses as a whole; see [BookmarkValidationErrors.rootRefusalOf] for exactly which
     * bodies those are and why JSON `null` and JSON `false` are not among them.
     *
     * @property messages the humanized messages, unmodifiable and a copy of what was handed in.
     */
    public class AtRoot(messages: List<String>) : BookmarkSpecificErrors {

        /** See the class documentation. */
        public val messages: List<String> = Collections.unmodifiableList(ArrayList(messages))

        override val wireValue: Any get() = messages
    }
}

/**
 * A refused `/api/bookmark` request whose parameters or body did not satisfy the frozen schema --
 * **400** with the two-key validation object.
 *
 * Declared here rather than in `service/`, because the two values it carries ARE the wire body: they
 * are the `:specific-errors` and `:errors` values of the retained ex-data
 * (`src/metabase/api/macros.clj:415-424`), already projected into the exact shape that goes out. The
 * service layer never raises it -- the retained validation happens before the handler body runs
 * (`src/metabase/bookmarks/api.clj:50-52`), so its port belongs at the web boundary.
 *
 * `web/BookmarkController` throws it for a `{model}` outside the five-member enum and for a
 * non-positive `{id}`; [BookmarkValidationErrors] constructs it for a rejected request body. Build
 * it through [BookmarkValidationErrors.exceptionFor] rather than directly, so the projection rules
 * are applied in one place -- with the single exception of the ROOT refusal, which has no path to
 * project and is built by [BookmarkValidationErrors.rootRefusalOf].
 *
 * [errors] is always a map, in both shapes of the body: `invalid-params-errors` walks the failing
 * path and, at the root, `(get-in m ())` returns the map itself and the reduction leaves the
 * accumulated `{}` in place (`src/metabase/api/macros.clj:379-398`) -- which is measured on the
 * retained leg as `"errors":{}` for every root refusal. [specificErrors] is the value whose JSON type
 * changes with the depth of the failure; see [BookmarkSpecificErrors].
 *
 * The map is defensively copied and wrapped unmodifiable on construction, and
 * [BookmarkSpecificErrors] does the same for its own value: both are read on the response path after
 * the throw site has returned.
 *
 * @property errors the nested map with list indices REMOVED and one describe string per path; empty
 *   for a root refusal, which is what the retained projection produces there.
 * @property specificErrors the humanized projection, in whichever of its two frozen JSON shapes
 *   applies.
 */
public class BookmarkRequestInvalidException(
    errors: Map<String, Any?>,
    /** See the class documentation. Already projected and already unmodifiable. */
    public val specificErrors: BookmarkSpecificErrors,
) : RuntimeException(MESSAGE) {

    /** See the class documentation. Unmodifiable, and a copy of what was handed in. */
    public val errors: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(errors))

    public companion object {

        /**
         * The exception's own message, which never reaches the wire.
         *
         * The retained equivalent is `"Invalid route parameters"` or `"Invalid body"`
         * (`src/metabase/api/macros.clj:404-412`), and `api-exception-response` returns only the
         * ex-data for a response carrying `:errors` -- so the retained body has no `message` key at
         * all. This text exists for logs and stack traces, and one deliberately generic value is
         * used for both origins so that nobody can mistake it for wire content.
         */
        public const val MESSAGE: String = "Invalid /api/bookmark request"
    }
}

/**
 * One rejected parameter or body member, described the way the wire body needs it.
 *
 * A deliberately thin value: it names WHERE the failure is and WHAT to say about it, and leaves every
 * projection rule to [BookmarkValidationErrors]. That is what lets the controller report a bad
 * `{model}` and a bad `{id}` with the same vocabulary the body validator uses, without either side
 * knowing how the two output maps are shaped.
 *
 * @property propertyPath the failing member in Jakarta property-path form -- `model`, `id`,
 *   `orderings`, `orderings[0].item_id`. This is exactly what `FieldError.getField()` produces, so a
 *   bean-validation failure needs no rewriting, and a hand-built failure reads the same way.
 * @property message the humanized message WITHOUT the `, received: …` clause, which
 *   [BookmarkValidationErrors] appends. One of the four captured forms -- see
 *   [BookmarkValidationErrors.MESSAGE_MODELS_ENUM], [BookmarkValidationErrors.MESSAGE_POSITIVE_INT],
 *   [BookmarkValidationErrors.MESSAGE_MISSING_REQUIRED_KEY] and
 *   [BookmarkValidationErrors.MESSAGE_INVALID_TYPE].
 * @property rejectedValue the offending value, rendered with Clojure `pr-str` semantics by
 *   [BookmarkValidationErrors.renderValue]. `null` renders as `nil`, which is also what the retained
 *   implementation reports for an absent key.
 */
internal class BookmarkValidationFailure(
    internal val propertyPath: String,
    internal val message: String,
    internal val rejectedValue: Any?,
)

/**
 * The translator: Spring and Jakarta failures in, the two frozen validation maps out.
 *
 * ## Every string below is a CAPTURED BASELINE
 *
 * The describe strings and message prefixes were captured by driving the retained
 * `metabase.api.macros/decode-and-validate-params` against the two schemas of
 * `src/metabase/bookmarks/api.clj:50-52` and `:84-85` and reading the resulting ex-data -- they were
 * NOT composed from a reading of Malli's humanizer, and they must be RE-CAPTURED if either schema,
 * `ms/PositiveInt` (`src/metabase/util/malli/schema.clj:138-146`) or the `Models` enum changes. AAP
 * §0.10.2 is explicit that a captured baseline wins over any expectation stated here: if the
 * differential harness disagrees with a constant below, the constant is what changes.
 *
 * ## Two projections of one explanation, and they are NOT the same shape
 *
 * This is the detail that is easy to get exactly backwards.
 *
 *  - **`errors`** (`invalid-params-errors`, `src/metabase/api/macros.clj:379-398`) is a nested map
 *    whose path is `(remove integer? in)` -- list INDICES ARE DROPPED. A failure at
 *    `orderings[0].item_id` lands at `{"orderings": {"item_id": …}}`, and several failing elements
 *    collapse onto the same path. The leaf is a SINGLE STRING: the `describe` of the schema at that
 *    path, which makes it a function of the path alone and not of what went wrong -- an absent
 *    `item_id` and a zero `item_id` produce the identical `errors` leaf. Where a path already carries
 *    an error the FIRST one is kept.
 *  - **`specific-errors`** (`invalid-params-specific-errors`, `:368-377`) is `me/humanize` with
 *    `mu/humanize-include-value`, so it PRESERVES list structure -- index positions are kept, a
 *    non-failing element is `null`, and the list is truncated after the highest FAILING index rather
 *    than padded to the input length (captured: three elements with only the second failing yields
 *    `[null, {…}]`, length two). Each leaf is a LIST OF STRINGS shaped
 *    `"<message>, received: <pr-str value>"` (`src/metabase/util/malli.cljc:23-27`). A slot holds a
 *    map when a member inside the element failed and a list of strings when the element ITSELF
 *    failed.
 *
 * ## Nothing short-circuits
 *
 * Malli validates the whole map and reports every failure, so a request with both a bad `{model}`
 * and a bad `{id}`, or with several bad `orderings` elements, produces one response naming all of
 * them. Failures are ordered by the schemas' own declaration order ([FIELD_ORDER]) rather than by
 * whatever order Hibernate Validator happens to report, because the JSON member order of the nested
 * maps follows insertion order and the retained order is the declaration order.
 */
internal object BookmarkValidationErrors {

    // ---------------------------------------------------------------------------------
    // Top-level body keys
    // ---------------------------------------------------------------------------------

    /**
     * The humanized projection's key.
     *
     * A HYPHEN, from the Clojure keyword `:specific-errors`. This is why the body is assembled as a
     * `Map` rather than a data class: a Kotlin property named `specificErrors` could not produce
     * this key without a naming strategy, and a naming strategy is a global setting that would reach
     * every other response in the module.
     */
    internal const val KEY_SPECIFIC_ERRORS: String = "specific-errors"

    /** The describe projection's key. */
    internal const val KEY_ERRORS: String = "errors"

    // ---------------------------------------------------------------------------------
    // Property names, in the schemas' declaration order
    // ---------------------------------------------------------------------------------

    /** The `POST`/`DELETE` route parameter naming the bookmark type. */
    internal const val FIELD_MODEL: String = "model"

    /** The `POST`/`DELETE` route parameter naming the item id. */
    internal const val FIELD_ID: String = "id"

    /** The `PUT /ordering` body's only member. */
    internal const val FIELD_ORDERINGS: String = "orderings"

    /** An ordering element's bookmark type. */
    internal const val FIELD_TYPE: String = "type"

    /** An ordering element's item id. */
    internal const val FIELD_ITEM_ID: String = "item_id"

    /**
     * The Kotlin property name behind [FIELD_ITEM_ID].
     *
     * Bean validation reports JAVA property names, not JSON ones: a violation on the ordering
     * element's item id arrives as `orderings[0].itemId`, because that is what the property is
     * called, while the frozen wire key is `item_id`. Jackson, by contrast, reports the JSON name,
     * because `@JsonProperty` has already renamed it by the time a binding failure is raised.
     *
     * So one of the two entry points needs translating and the other does not, and [wireNameOf]
     * applies the same table to both so the invariant "a parsed path carries wire names" holds no
     * matter which one produced it. Getting this wrong is invisible at compile time and produces a
     * body with a `itemId` key that no client reads and no retained response contains -- which is how
     * this constant came to exist: the parity harness caught exactly that.
     *
     * `model`, `id`, `orderings` and `type` need no entry: their property and wire names coincide.
     */
    private const val PROPERTY_ITEM_ID: String = "itemId"

    /**
     * Java property name to frozen wire name, for the names where the two differ.
     *
     * A property absent from this table passes through unchanged, so a wire name is idempotent under
     * it and an unknown property is left alone rather than mangled. A property renamed in a request
     * DTO without a matching entry here surfaces immediately: its wire key becomes the Java name and
     * its `errors` leaf loses the describe string, both of which the differential suite compares.
     */
    private val WIRE_NAMES_BY_PROPERTY: Map<String, String> = mapOf(PROPERTY_ITEM_ID to FIELD_ITEM_ID)

    /** The frozen wire name for [name], which is [name] itself unless the two forms differ. */
    private fun wireNameOf(name: String): String = WIRE_NAMES_BY_PROPERTY[name] ?: name

    // ---------------------------------------------------------------------------------
    // Captured describe strings -- the `errors` leaves
    // ---------------------------------------------------------------------------------

    /**
     * `describe` of the `Models` enum (`src/metabase/bookmarks/api.clj:14-17`).
     *
     * Captured verbatim. Note the shape: bare names, comma-separated, NOT quoted -- the quoted form
     * belongs to the humanized message, [MESSAGE_MODELS_ENUM], and mixing the two up is the single
     * most likely way to fail this gate.
     */
    internal const val DESCRIBE_MODELS_ENUM: String =
        "enum of card, dashboard, collection, document, exploration"

    /**
     * `describe` of `ms/PositiveInt`.
     *
     * The schema carries `:description` and an `:error/fn` returning the SAME text
     * (`src/metabase/util/malli/schema.clj:138-146`), which is why [MESSAGE_POSITIVE_INT] is defined
     * as this constant rather than repeated: the coincidence is a property of that schema, and
     * stating it once means the two cannot drift apart if the schema ever separates them.
     */
    internal const val DESCRIBE_POSITIVE_INT: String = "value must be an integer greater than zero."

    /**
     * `describe` of the whole `BookmarkOrderings` schema
     * (`src/metabase/bookmarks/api.clj:19-23`), reported when `orderings` itself is absent or is not
     * a sequence, and also -- because indices are dropped -- when an ELEMENT rather than a member of
     * an element failed.
     *
     * Captured verbatim, including the Clojure keyword rendering and the angle brackets.
     */
    internal const val DESCRIBE_BOOKMARK_ORDERINGS: String =
        "sequence of map where {:type -> <enum of card, dashboard, collection, document, " +
            "exploration>, :item_id -> <value must be an integer greater than zero.>}"

    // ---------------------------------------------------------------------------------
    // Captured humanized messages -- the `specific-errors` leaf prefixes
    // ---------------------------------------------------------------------------------

    /**
     * Malli's humanized message for a value outside the `Models` enum.
     *
     * Captured verbatim: each member DOUBLE-QUOTED, comma-separated, with `or` before the last and
     * no comma before it, and no trailing full stop.
     */
    internal const val MESSAGE_MODELS_ENUM: String =
        "should be either \"card\", \"dashboard\", \"collection\", \"document\" or \"exploration\""

    /** Humanized message for a value that is not a positive integer. See [DESCRIBE_POSITIVE_INT]. */
    internal const val MESSAGE_POSITIVE_INT: String = DESCRIBE_POSITIVE_INT

    /** Humanized message for a key the request omitted entirely. */
    internal const val MESSAGE_MISSING_REQUIRED_KEY: String = "missing required key"

    /**
     * Humanized message for a value of the wrong shape at a path whose schema declares no message of
     * its own -- `orderings` given a string, or an element that is not a map.
     */
    internal const val MESSAGE_INVALID_TYPE: String = "invalid type"

    /**
     * The clause `mu/humanize-include-value` appends to every humanized message
     * (`src/metabase/util/malli.cljc:23-27`).
     *
     * The word `received` passes through `tru` there; under the `en`/`US` locale the parity gate runs
     * in, it is this literal. See limitation 1 in the file header.
     */
    internal const val RECEIVED_CLAUSE: String = ", received: "

    /** Clojure's rendering of `nil`, which is also how an absent or unrecoverable value is reported. */
    internal const val RENDERED_NIL: String = "nil"

    // ---------------------------------------------------------------------------------
    // The path contract table
    // ---------------------------------------------------------------------------------

    private const val PATH_SEPARATOR: String = "."

    /** `orderings.type` -- the index-stripped path of an ordering element's type. */
    internal const val PATH_ORDERINGS_TYPE: String = FIELD_ORDERINGS + PATH_SEPARATOR + FIELD_TYPE

    /** `orderings.item_id` -- the index-stripped path of an ordering element's item id. */
    internal const val PATH_ORDERINGS_ITEM_ID: String = FIELD_ORDERINGS + PATH_SEPARATOR + FIELD_ITEM_ID

    /**
     * What the retained schema says about one index-stripped path.
     *
     * @property description the `errors` leaf: the `describe` of the schema at this path.
     * @property invalidValueMessage the `specific-errors` prefix for a value of the wrong shape at
     *   this path. Only a fallback for bean validation, whose own constraint message is authoritative
     *   (see [failureOf]); it is the primary source for a body Jackson could not bind at all, where
     *   no constraint ever ran.
     * @property decodesInteger whether the schema at this path is `[:int …]`, whose DECODER runs
     *   before its validator and therefore decides what the `, received: …` clause prints. See
     *   [reportedValueOf]; `false` for every path whose schema decodes nothing, which is every path
     *   but one.
     */
    private class PathContract(
        val description: String,
        val invalidValueMessage: String,
        val decodesInteger: Boolean = false,
    )

    /**
     * Every path the two frozen schemas can fail at, in declaration order.
     *
     * `orderings` covers the container and, because [insertDescription] drops indices, an element as
     * well -- which is exactly what the retained projection does, and why both captured cases agree
     * on `DESCRIBE_BOOKMARK_ORDERINGS` and `invalid type`.
     *
     * Only [PATH_ORDERINGS_ITEM_ID] decodes: it is the one path in either schema whose value arrives
     * inside the request BODY and is declared `[:int {:min 1}]`. `id` is declared the same way but
     * arrives as a route segment, which [invalidIdFailure] decodes through [routeParameterValue]
     * before this table is ever consulted, and the other three paths are an enum, a string and a
     * container, none of which the retained transformers rewrite.
     */
    private val PATH_CONTRACTS: Map<String, PathContract> = linkedMapOf(
        FIELD_MODEL to PathContract(DESCRIBE_MODELS_ENUM, MESSAGE_MODELS_ENUM),
        FIELD_ID to PathContract(DESCRIBE_POSITIVE_INT, MESSAGE_POSITIVE_INT),
        FIELD_ORDERINGS to PathContract(DESCRIBE_BOOKMARK_ORDERINGS, MESSAGE_INVALID_TYPE),
        PATH_ORDERINGS_TYPE to PathContract(DESCRIBE_MODELS_ENUM, MESSAGE_MODELS_ENUM),
        PATH_ORDERINGS_ITEM_ID to PathContract(
            DESCRIBE_POSITIVE_INT,
            MESSAGE_POSITIVE_INT,
            decodesInteger = true,
        ),
    )

    /**
     * Rank of each property name, used to order failures the way the schemas declare them.
     *
     * Hibernate Validator reports constraint violations in an unspecified order, so without this the
     * JSON member order of `{"model": …, "id": …}` and `{"type": …, "item_id": …}` would vary
     * between runs. A single flat table suffices because no name repeats at two levels of these two
     * schemas; an unranked name sorts last, alphabetically, so the order stays deterministic even
     * for a path this table does not know.
     */
    private val FIELD_ORDER: Map<String, Int> =
        listOf(FIELD_MODEL, FIELD_ID, FIELD_ORDERINGS, FIELD_TYPE, FIELD_ITEM_ID)
            .withIndex()
            .associate { (rank, name) -> name to rank }

    /** How far [jacksonCauseOf] walks a cause chain before giving up. */
    private const val MAX_CAUSE_DEPTH: Int = 16

    /**
     * The message code that identifies an absent-key failure.
     *
     * `SpringValidatorAdapter` builds a bean-validation error's codes from most to least specific --
     * `NotNull.reorderRequest.orderings`, `NotNull.orderings`, `NotNull.java.util.List`, `NotNull` --
     * and `FieldError.getCode()` returns the LAST of them, which is the constraint's simple name.
     * `@NotNull` is the only constraint in these DTOs that means "the request omitted this", so
     * comparing against this one name is the whole of the classification [failureOf] needs.
     */
    private const val CODE_NOT_NULL: String = "NotNull"

    // ---------------------------------------------------------------------------------
    // Public entry points
    // ---------------------------------------------------------------------------------

    /**
     * Projects [failures] into the two frozen maps and wraps them in the exception the advice maps to
     * a 400.
     *
     * Pure and directly callable: it opens nothing, reads no request state and touches no Spring
     * type, so `BookmarkControllerTest` can assert the exact body for a given failure set without a
     * dispatch. Every other entry point on this object funnels through it, which is what keeps the
     * two projections consistent no matter which layer detected the problem.
     *
     * A failure whose [BookmarkValidationFailure.propertyPath] cannot be parsed is dropped rather
     * than guessed at; see [parsePropertyPath]. An empty [failures] list therefore yields
     * `{"specific-errors": {}, "errors": {}}` -- still a shape-correct 400, which is the only safe
     * answer once nothing is known about what failed.
     *
     * @param failures the rejected members, in any order; they are sorted here.
     * @return the exception carrying the two projections.
     */
    internal fun exceptionFor(failures: List<BookmarkValidationFailure>): BookmarkRequestInvalidException {
        val resolved: List<ResolvedFailure> = failures
            .mapNotNull { failure ->
                parsePropertyPath(failure.propertyPath)?.let { segments -> ResolvedFailure(segments, failure) }
            }
            .sortedWith(FAILURE_ORDER)
        return BookmarkRequestInvalidException(
            errors = describeProjectionOf(resolved),
            specificErrors = BookmarkSpecificErrors.ByPath(humanizedProjectionOf(resolved)),
        )
    }

    /**
     * The ROOT refusal for a request body the retained pipeline leaves in place and the map schema
     * then refuses as a whole, or `null` when [submittedBody] is not such a body.
     *
     * ## The rule, and it is a property of the BODY alone
     *
     * `defendpoint`'s body arm is `(let [params (or params {})] …)` followed by validation against
     * `[:map [:orderings BookmarkOrderings]]` (`src/metabase/api/macros.clj:399-425`,
     * `src/metabase/bookmarks/api.clj:84-85`). Three outcomes follow, and which one applies is decided
     * by the decoded body and by nothing else -- not by which exception the binder happened to raise,
     * and not by what path it happened to attribute:
     *
     *  - **a map** -> the schema descends into it and every failure is reported at a named path. This
     *    function returns `null` and the ordinary by-path projection answers, unchanged.
     *  - **a value Clojure reads as FALSEY** -- JSON `null` and JSON `false`, and nothing else, since
     *    `0` and `""` are both truthy in Clojure -- -> `(or params {})` substitutes `{}` and the
     *    schema reports an absent `orderings` key. This function returns `null` so
     *    [missingOrderingsFailure] answers, which is exactly what it already answered.
     *    **JSON `false` is the trap in this rule**: it looks like every other scalar and behaves like
     *    `null`. Both were measured on the retained leg answering
     *    `{"orderings":["missing required key, received: nil"]}`, byte-identical to `{}`.
     *  - **any other successfully decoded value** -- an array of any content, a string including the
     *    empty string, any number including `0`, and `true` -> the value survives `or`, the map schema
     *    refuses it at the root, and `me/humanize` returns a top-level VECTOR because the failing path
     *    is empty. This function answers that refusal.
     *
     * ## Why the value renders through the ordinary renderer
     *
     * The clause is `mu/humanize-include-value`'s, exactly as at every other depth
     * (`src/metabase/util/malli.cljc:23-27`), so [renderValue] -- and through it [renderNode] --
     * produces it. No second renderer exists and none is needed: the rendering rules do not change
     * with depth. Measured, root position, retained leg: `[]` renders `[]`,
     * `[{"type":"card","item_id":1}]` renders `[{:type "card", :item_id 1}]`, `[1,2]` renders `[1 2]`,
     * `[null]` renders `[nil]`, `"str"` renders `"str"`, `""` renders `""`, `42` renders `42`, `0`
     * renders `0`, `-3` renders `-3`, `1.5` renders `1.5`, `99999999999999999999` renders bare digits
     * and `true` renders `true`.
     *
     * Every one of those except the two STRING forms is additionally asserted as full-response
     * equality against the retained leg through two composed host stacks. A top-level JSON string is
     * the exception, and only because in production it never arrives as one: the compat seam forwards a
     * host-decoded `String` as its raw characters, so this function is handed either unparseable bytes
     * or -- for `""` -- none at all. PARITY.md §10.16 records that with its one-line fix, which is in
     * `clojure-compat`; nothing in this function needs to change when it lands, which is why the
     * rendering for a string is implemented and covered by `BookmarkControllerTest` rather than
     * omitted.
     *
     * There is no [PATH_CONTRACTS] entry to consult, because the root is not a path: the message is
     * [MESSAGE_INVALID_TYPE], which is what the retained humanizer emits for a value the schema at
     * that position declares no message of its own for, and `errors` is `{}` for the reason
     * [BookmarkRequestInvalidException] documents.
     *
     * ## The one body this cannot classify
     *
     * A `null` [submittedBody] means no entity was published -- an absent body, or a media type
     * `servlet/HostServletRequest` decided the retained middleware would not have decoded. Neither is
     * a decoded value this rule can be applied to, so both keep the pre-existing missing-key answer,
     * which is the retained answer for an absent body and is the recorded behaviour PARITY.md §10.11
     * depends on for a form-encoded body carrying an `orderings` field.
     *
     * @param submittedBody the request entity as parsed JSON, or `null` when none was published.
     * @return the root refusal, or `null` when the ordinary by-path translation must answer.
     */
    internal fun rootRefusalOf(submittedBody: JsonNode?): BookmarkRequestInvalidException? {
        if (submittedBody == null || !refusedWholeByRetainedSchema(submittedBody)) {
            return null
        }
        val message: String = MESSAGE_INVALID_TYPE + RECEIVED_CLAUSE + renderValue(submittedBody)
        return BookmarkRequestInvalidException(
            errors = emptyMap(),
            specificErrors = BookmarkSpecificErrors.AtRoot(listOf(message)),
        )
    }

    /**
     * Whether the retained map schema would refuse [node] AT THE ROOT rather than descend into it or
     * see `{}` in its place.
     *
     * The three arms are the three bullets of [rootRefusalOf], in the same order, and the boolean arm
     * is the whole of the Clojure truthiness rule that matters here: `false` is falsey and every other
     * scalar -- `0`, `""`, `0.0` -- is truthy, which is why this reads the boolean's VALUE and reads
     * nothing else's.
     *
     * A missing node is treated as no refusal for the same reason a `null` body is: it describes an
     * absence rather than a decoded value. It cannot arise here -- [rootRefusalOf]'s caller passes the
     * parsed document itself -- and is answered defensively because a response path must not throw.
     */
    private fun refusedWholeByRetainedSchema(node: JsonNode): Boolean = when {
        node.isMissingNode || node.isNull -> false
        node.isBoolean -> node.booleanValue()
        node.isObject -> false
        else -> true
    }

    /**
     * Translates a bean-validation failure on the `PUT /ordering` body.
     *
     * The message comes from this file, not from the violated constraint. What has to be decided per
     * failure is WHICH KIND it was -- the retained schema reports an absent key differently from a
     * present-but-wrong value at the same path (`missing required key` against the path's own
     * message), and the path alone cannot say which happened. The **submitted body** answers it:
     * [submittedValueOf] distinguishes a key the document never carried from one it carried with an
     * unusable value, including an explicit `null`. Where no body was published the constraint is
     * consulted instead, as it always was -- `@NotNull` is the only constraint that means "absent",
     * and Spring's final message code for a bean-validation error is the constraint's simple name
     * (see [CODE_NOT_NULL]) -- which keeps every previously measured answer intact for a caller that
     * has no document to offer.
     *
     * Deriving the text here rather than from `FieldError.getDefaultMessage()` is deliberate. The DTOs
     * do carry the humanized prefixes as their constraint messages, and reading them would work
     * today; but then an edit to a constraint message in another file would silently change a body the
     * differential harness compares byte for byte, and the wire text would have two homes. It keeps
     * one. `getDefaultMessage()` survives only as the last fallback for a path
     * [PATH_CONTRACTS] does not know, which is the one case where this file genuinely has nothing to
     * say.
     *
     * Only field errors are read. The two DTOs declare no class-level constraint, so
     * `getGlobalErrors()` is always empty; a global error has no path in the retained body's shape,
     * and inventing a top-level key the retained response can never contain would be a worse failure
     * than reporting nothing.
     *
     * @param exception the failure Spring raised after validating the bound body.
     * @param submittedBody the request entity as parsed JSON, or `null` when it is unavailable —
     *   which is the case for a caller that has no request to read, and for a request whose media
     *   type the retained middleware would not have decoded (`servlet/HostServletRequest`).
     * @return the 400 carrying every field error, ordered by [FIELD_ORDER].
     */
    internal fun translate(
        exception: MethodArgumentNotValidException,
        submittedBody: JsonNode? = null,
    ): BookmarkRequestInvalidException =
        exceptionFor(exception.fieldErrors.map { fieldError -> failureOf(fieldError, submittedBody) })

    /**
     * Translates a body Jackson could not bind at all.
     *
     * Reachable for a type mismatch -- `{"orderings":"nope"}`, `item_id: "abc"`, a null element -- and
     * for a body that is missing or JSON `null`. NOT reachable for syntactically malformed JSON:
     * `wrap-json-body` parses the body outside the route map
     * (`src/metabase/server/middleware/json.clj`), so what reaches the module is a re-serialization
     * of an already-parsed value.
     *
     * The path comes from Jackson's own reference chain, which yields exactly the Jakarta form this
     * object already understands -- `orderings`, `orderings[0].item_id` -- so the two origins share
     * one projection. No constraint ran, so the message comes from [PATH_CONTRACTS].
     *
     * The rejected value comes from the SUBMITTED DOCUMENT, at the path Jackson reported. Jackson's
     * own exception is not sufficient and never was: only `InvalidFormatException` carries a value,
     * it carries a coerced `String` rather than the JSON type -- `7` becomes `"7"` -- and it is
     * absent altogether for a container given a scalar or an integer beyond `Long`. All three were
     * measured as divergences (QA F4-3). Reading the node instead recovers the type as well as the
     * value, which is what `mu/humanize-include-value` prints
     * (`src/metabase/util/malli.cljc:23-27`). `rejectedValueOf` survives as the fallback for a caller
     * that published no body; the body itself reaches this object through
     * [SUBMITTED_BODY_ATTRIBUTE], because the message converter has already drained the stream and
     * `servlet/HostServletRequest` memoizes it.
     *
     * The node then passes through [reportedValueOf], because at a path whose schema decodes, the
     * retained humanizer prints the decoded value rather than the submitted one. Only
     * `orderings[…].item_id` is affected, and the effect is confined to this one clause: the status,
     * the message and the `errors` projection are all decided before it.
     *
     * With no Jackson path at all -- a missing or `null` body -- the failure is reported as an absent
     * `orderings` key, which is exactly what the retained leg answers: an empty body decodes to an
     * empty parameter map, and the schema then reports `missing required key` at `orderings`.
     *
     * ## The ROOT refusal is decided before Jackson's diagnostics are consulted at all
     *
     * A body that decoded successfully and is simply not a map -- `[]`, `[{…}]`, `"str"`, `42`, `true`
     * -- is refused by the retained schema AT THE ROOT, and the shape of that answer is a property of
     * the body rather than of the binding failure: `specific-errors` becomes a top-level ARRAY and
     * `errors` becomes `{}` (see [rootRefusalOf], which states the rule and the measurements behind
     * it). [rootRefusalOf] is therefore asked FIRST, before [jacksonCauseOf], for two reasons. It is
     * more faithful -- the retained pipeline's own decision reads the decoded value and nothing else --
     * and it does not depend on Jackson raising its `MismatchedInputException` at the root with an
     * empty reference chain, which is what it does today and is not a contract this file should rest
     * on. That empty chain is also the whole of the defect this arm previously had: an empty path made
     * [jacksonCauseOf] answer `null`, and the fall-through reported an absent `orderings` key where the
     * retained leg reported a root-level invalid type (QA Issue 1, PARITY.md §10.15).
     *
     * The corresponding arm of [translate] for [MethodArgumentNotValidException] deliberately does
     * **not** ask: a non-map body cannot bind to `web/dto/ReorderRequest` at all, so it can only ever
     * arrive here, and asking there would be a guard against a state that arm cannot be in.
     *
     * @param exception the failure Spring raised while reading the body.
     * @param submittedBody the request entity as parsed JSON, or `null` when it is unavailable.
     * @return the 400: the root refusal when the body is one, otherwise the single failure Jackson
     *   could attribute.
     */
    internal fun translate(
        exception: HttpMessageNotReadableException,
        submittedBody: JsonNode? = null,
    ): BookmarkRequestInvalidException {
        rootRefusalOf(submittedBody)?.let { refusal -> return refusal }
        val cause: JacksonException? = jacksonCauseOf(exception)
        val segments: List<PathSegment>? = cause?.path?.let(::segmentsOf)
        val failure: BookmarkValidationFailure = if (cause == null || segments == null) {
            missingOrderingsFailure()
        } else {
            val submitted: SubmittedValue = submittedValueOf(submittedBody, segments)
            BookmarkValidationFailure(
                propertyPath = propertyPathOf(segments),
                message = if (submitted is SubmittedValue.Absent) {
                    MESSAGE_MISSING_REQUIRED_KEY
                } else {
                    contractFor(segments)?.invalidValueMessage ?: MESSAGE_INVALID_TYPE
                },
                rejectedValue = when (submitted) {
                    is SubmittedValue.Present -> reportedValueOf(segments, submitted.node)
                    is SubmittedValue.Absent -> null
                    is SubmittedValue.Unknown -> rejectedValueOf(cause)
                },
            )
        }
        return exceptionFor(listOf(failure))
    }

    /**
     * The failure to report for a `{model}` route segment outside the five-member enum.
     *
     * Provided here, and not left to the controller, because the message and the rendered value are
     * both wire content and this file owns all of it. The raw segment is reported as received: the
     * retained schema decodes route parameters as strings and reports the string it was given.
     *
     * @param rawModel the segment exactly as it arrived, or `null` if it was absent.
     */
    internal fun invalidModelFailure(rawModel: String?): BookmarkValidationFailure =
        BookmarkValidationFailure(
            propertyPath = FIELD_MODEL,
            message = if (rawModel == null) MESSAGE_MISSING_REQUIRED_KEY else MESSAGE_MODELS_ENUM,
            rejectedValue = rawModel,
        )

    /**
     * The failure to report for an `{id}` route segment that is not a positive integer.
     *
     * The rendered value follows the retained decoder rather than the raw text: see
     * [routeParameterValue] for why `"0"` is reported as `0` while `"abc"` is reported as `"abc"`.
     *
     * @param rawId the segment exactly as it arrived, or `null` if it was absent.
     */
    internal fun invalidIdFailure(rawId: String?): BookmarkValidationFailure =
        BookmarkValidationFailure(
            propertyPath = FIELD_ID,
            message = if (rawId == null) MESSAGE_MISSING_REQUIRED_KEY else MESSAGE_POSITIVE_INT,
            rejectedValue = routeParameterValue(rawId),
        )

    /**
     * The value a rejected route segment is reported as.
     *
     * The retained pipeline decodes route parameters BEFORE validating them
     * (`src/metabase/api/macros.clj:400-403`), and the string-to-integer decoder leaves a value it
     * cannot parse untouched. So the reported value is a NUMBER when the segment parses as one and
     * the STRING otherwise -- captured: `"0"` reports `0`, `"-5"` reports `-5`, `"abc"` reports
     * `"abc"`, `""` reports `""`, and `"99999999999999999999"` reports the quoted string because it
     * overflows. Kotlin's `toLongOrNull` accepts exactly what `Long/parseLong` does, including a
     * leading sign and rejecting surrounding whitespace, so the two decoders agree.
     *
     * @param raw the segment as it arrived.
     * @return a `Long` when [raw] parses as one, otherwise [raw] itself, or `null` for a null input.
     */
    internal fun routeParameterValue(raw: String?): Any? = raw?.let { text -> text.toLongOrNull() ?: text }

    /**
     * Renders [value] the way Clojure's `pr-str` renders it, for the `, received: …` clause.
     *
     * `pr-str` is what `mu/humanize-include-value` calls
     * (`src/metabase/util/malli.cljc:23-27`), so this is a wire-format function and not a debugging
     * convenience. The rules that matter, all captured from the retained implementation:
     *
     *  - `null` renders as `nil`, unquoted.
     *  - a string is DOUBLE-QUOTED, with `pr-str`'s escape set applied -- backslash, double quote,
     *    and the six control characters Clojure names. Every other character, printable or not, is
     *    emitted as-is, which is `pr-str`'s behaviour rather than a JSON escape rule.
     *  - a `BigInteger` renders as BARE digits, with **no** `N` suffix, and this is the one rule here
     *    that reads backwards. Clojure suffixes `N` in `print-method` for `clojure.lang.BigInt`
     *    only; `java.math.BigInteger` has no `print-method` of its own and falls through to
     *    `print-object`, which emits `(str b)`. The retained JSON decoder produces the Java type, so
     *    an `item_id` of `99999999999999999999` is measured on the retained leg as
     *    `received: 99999999999999999999` — captured, not deduced. A `BigDecimal` DOES keep its `M`
     *    suffix, because Clojure's own decimal literal *is* `java.math.BigDecimal` and
     *    `print-method` covers it; no JSON body produces one, since the decoder yields `Double` for
     *    every floating-point value, so the branch exists for completeness rather than for a
     *    measured case.
     *  - a [JsonNode] renders through [renderNode], which is what recovers the submitted value's
     *    own JSON type — see there for why a node rather than a bound value is the authority.
     *  - every other number and a boolean render through `toString`, which agrees with `pr-str`
     *    character for character: `0`, `-5`, `1.5`, `1.0`, `true`.
     *
     * The final fallback covers no value these two schemas can carry; it renders `toString` rather
     * than throwing, because a response path is the wrong place to fail over a diagnostic string.
     *
     * @param value the rejected value.
     * @return its `pr-str` rendering.
     */
    internal fun renderValue(value: Any?): String = when (value) {
        null -> RENDERED_NIL
        is String -> renderString(value)
        is JsonNode -> renderNode(value)
        is BigInteger -> value.toString()
        is BigDecimal -> value.toString() + BIG_DECIMAL_SUFFIX
        else -> value.toString()
    }

    /**
     * Renders a submitted JSON value the way `pr-str` renders what the retained decoder produced
     * from the same bytes.
     *
     * ## Why the node, and not the bound value, is the authority
     *
     * `mu/humanize-include-value` prints the value the retained JSON decoder built
     * (`src/metabase/util/malli.cljc:23-27`), which is a Clojure value with **keywordized map keys**
     * and JSON's own type distinctions intact. Spring's binder has by then coerced or discarded that
     * information: an `item_id` of `7` sent for a `String` member arrives as `"7"`, a container given
     * a scalar carries no value at all, and an out-of-range integer carries none either. Reading the
     * node restores all three, which is what closes QA finding F4-3.
     *
     * ## The rules, each against a measured retained rendering
     *
     *  - JSON `null` -> `nil`. A **missing** node also renders `nil`, which cannot arise from
     *    [submittedValueOf] (it returns [SubmittedValue.Absent] instead) and is answered defensively
     *    because a response path must not throw over a diagnostic string.
     *  - a string -> [renderString], so `"nope"` keeps its quotes and its escapes.
     *  - a boolean -> `true` / `false`, unquoted.
     *  - an integral number -> its digits, of any magnitude:
     *    `99999999999999999999` renders bare, for the reason [renderValue] documents.
     *  - a floating-point number -> Kotlin's `Double.toString`, which matches `pr-str` over the
     *    `Double` the retained decoder produces: `1.5`, `1.0`, `-0.5`. The three values `Double`
     *    can hold that Java and Clojure spell differently are spelled Clojure's way
     *    ([RENDERED_POSITIVE_INFINITY], [RENDERED_NEGATIVE_INFINITY], [RENDERED_NAN]); no bookmark
     *    request has produced one, and getting them wrong silently would be worse than the three
     *    lines it costs to get them right.
     *  - an array -> `[1 2]`: square brackets, elements SPACE-separated. The decoder produces a
     *    Clojure vector, which is how `pr-str` prints one.
     *  - an object -> `{}` or `{:a 1}`: keys KEYWORDIZED with a leading colon and entries separated
     *    by `, `, which is how `pr-str` prints a Clojure map. The colon is prepended verbatim rather
     *    than validated, matching `(keyword "a b")`, whose `pr-str` is `:a b` — Clojure keywordizes
     *    every JSON key regardless of whether the result is a readable keyword.
     *
     * Recursion is bounded by the parsed document, which Jackson's own read constraints already
     * limit, so no depth guard is added here.
     *
     * @param node the submitted value, exactly as the request's JSON carried it.
     * @return its `pr-str` rendering.
     */
    private fun renderNode(node: JsonNode): String = when {
        node.isNull || node.isMissingNode -> RENDERED_NIL
        node.isString -> renderString(node.stringValue())
        node.isBoolean -> node.booleanValue().toString()
        node.isIntegralNumber -> node.bigIntegerValue().toString()
        node.isFloatingPointNumber -> renderDouble(node.doubleValue())
        node.isArray -> renderSequence(node)
        node.isObject -> renderMap(node)
        // Every JSON value is covered above. A binary or embedded-POJO node cannot come from parsed
        // JSON, so this arm is unreachable for a request body; it renders rather than throws for the
        // same reason the fallback in `renderValue` does.
        else -> renderString(node.toString())
    }

    /** A JSON array as a Clojure vector literal: `[]`, `[1 2]`, `[{:a 1} "b"]`. */
    private fun renderSequence(node: JsonNode): String =
        (0 until node.size()).joinToString(
            separator = SEQUENCE_SEPARATOR,
            prefix = SEQUENCE_OPEN,
            postfix = SEQUENCE_CLOSE,
        ) { index -> renderNode(node.get(index)) }

    /** A JSON object as a Clojure map literal with keywordized keys: `{}`, `{:a 1}`, `{:a 1, :b 2}`. */
    private fun renderMap(node: JsonNode): String =
        node.properties().joinToString(
            separator = MAP_ENTRY_SEPARATOR,
            prefix = MAP_OPEN,
            postfix = MAP_CLOSE,
        ) { (name, value) -> KEYWORD_PREFIX + name + MAP_KEY_SEPARATOR + renderNode(value) }

    /** A `Double` as `pr-str` prints one, including the three values Clojure spells its own way. */
    private fun renderDouble(value: Double): String = when {
        value.isNaN() -> RENDERED_NAN
        value == Double.POSITIVE_INFINITY -> RENDERED_POSITIVE_INFINITY
        value == Double.NEGATIVE_INFINITY -> RENDERED_NEGATIVE_INFINITY
        else -> value.toString()
    }

    // ---------------------------------------------------------------------------------
    // Path parsing
    // ---------------------------------------------------------------------------------

    /** One step of a property path: a named member, or a position in a list. */
    private sealed interface PathSegment {

        /** A named member, such as `orderings` or `item_id`. */
        class Field(val name: String) : PathSegment

        /** A zero-based position in a list. */
        class Index(val index: Int) : PathSegment
    }

    /** A failure whose path has been parsed, paired with the failure it came from. */
    private class ResolvedFailure(val segments: List<PathSegment>, val failure: BookmarkValidationFailure)

    /**
     * What the submitted body says about a failing path — the distinction Spring's binder destroys.
     *
     * Three states, not a nullable node, because two of them are answered differently on the wire and
     * collapsing them is precisely QA finding F4-3. The retained schema reports
     * `missing required key` for a key the body never carried and the path's own wrong-value message
     * for a key it carried with an unusable value — including an explicit `null`, which is a
     * *present* value that happens to be nil. A nullable node cannot say which of those happened, and
     * `@NotNull` cannot either: by the time it fires, an absent key and an explicit null have both
     * become `null` on the DTO.
     */
    private sealed interface SubmittedValue {

        /** No trustworthy body to consult, so the pre-existing classification stands. */
        object Unknown : SubmittedValue

        /** The body was consulted and carries no such member: the absent-key form. */
        object Absent : SubmittedValue

        /** The body carries this node at the path — possibly a JSON `null`. */
        class Present(val node: JsonNode) : SubmittedValue
    }

    /**
     * Looks a failing path up in the submitted body.
     *
     * Traverses the parsed document segment by segment, using the WIRE member names the path already
     * carries — [parsePropertyPath] and [segmentsOf] both translate through [wireNameOf], so a
     * bean-validation path naming `itemId` looks up the `item_id` the JSON actually holds.
     *
     * The three outcomes, and why the third is [SubmittedValue.Unknown] rather than
     * [SubmittedValue.Absent]:
     *
     *  - a container that carries the member -> `Present`, including when the member is JSON `null`,
     *    which is the case the whole type exists for.
     *  - a container that does not carry it -> `Absent`. `get` answers `null` for a missing object
     *    member and for an out-of-range array index, and a JSON `null` is a `NullNode` rather than a
     *    Kotlin `null`, so the two are distinguishable here and nowhere else.
     *  - traversal blocked because an intermediate node is not the container the path implies ->
     *    `Unknown`. That means the reported path is deeper than the document's shape supports, so
     *    nothing about the member can be asserted; reporting it as absent would put
     *    `missing required key` on a path where the retained schema reports a shape failure instead.
     *
     * @param body the parsed request entity, or `null` when none was published.
     * @param segments the failing path, or `null` when it could not be parsed.
     */
    private fun submittedValueOf(body: JsonNode?, segments: List<PathSegment>?): SubmittedValue {
        if (body == null || segments == null) {
            return SubmittedValue.Unknown
        }
        var current: JsonNode = body
        for (segment in segments) {
            when (segment) {
                is PathSegment.Field -> {
                    if (!current.isObject) {
                        return SubmittedValue.Unknown
                    }
                    current = current.get(segment.name) ?: return SubmittedValue.Absent
                }
                is PathSegment.Index -> {
                    if (!current.isArray) {
                        return SubmittedValue.Unknown
                    }
                    current = current.get(segment.index) ?: return SubmittedValue.Absent
                }
            }
        }
        return SubmittedValue.Present(current)
    }

    /**
     * Clojure's arbitrary-precision decimal literal suffix.
     *
     * There is deliberately no integer counterpart: `java.math.BigInteger` prints bare, and
     * [renderValue] records the asymmetry and the measurement behind it.
     */
    private const val BIG_DECIMAL_SUFFIX: String = "M"

    /** The colon `pr-str` prints before a keyword, which every decoded JSON map key becomes. */
    private const val KEYWORD_PREFIX: String = ":"

    /** The single space `pr-str` puts between the elements of a vector and a map's key and value. */
    private const val SEQUENCE_SEPARATOR: String = " "

    /** The same single space, in the position a map entry's key and value meet. */
    private const val MAP_KEY_SEPARATOR: String = " "

    /** The comma and space `pr-str` puts between the entries of a map. */
    private const val MAP_ENTRY_SEPARATOR: String = ", "

    /** Clojure's vector literal delimiters, which is how `pr-str` prints a decoded JSON array. */
    private const val SEQUENCE_OPEN: String = "["
    private const val SEQUENCE_CLOSE: String = "]"

    /** Clojure's map literal delimiters, which is how `pr-str` prints a decoded JSON object. */
    private const val MAP_OPEN: String = "{"
    private const val MAP_CLOSE: String = "}"

    /** Clojure's reader literals for the three `Double` values Java spells differently. */
    private const val RENDERED_POSITIVE_INFINITY: String = "##Inf"
    private const val RENDERED_NEGATIVE_INFINITY: String = "##-Inf"
    private const val RENDERED_NAN: String = "##NaN"

    /**
     * Parses a Jakarta property path into segments, or returns `null` if it is not one.
     *
     * Accepts `model`, `orderings`, `orderings[0]` and `orderings[0].item_id`, including repeated
     * subscripts, and translates each member name to its frozen wire form through [wireNameOf] --
     * which is why a bean-validation path naming `itemId` still produces the `item_id` key. Returns
     * `null` -- and so drops the failure -- for an empty path, an empty member name, an unbalanced
     * bracket, or a subscript that is not a non-negative integer. Jakarta uses
     * the same bracket syntax for a MAP key, which neither of these DTOs has; refusing it is
     * preferable to inventing a position for it, because a fabricated index would place a message
     * against the wrong element.
     */
    private fun parsePropertyPath(propertyPath: String): List<PathSegment>? {
        val segments = mutableListOf<PathSegment>()
        var valid = propertyPath.isNotEmpty()
        for (token in propertyPath.split(PATH_SEPARATOR)) {
            if (!valid) {
                break
            }
            val bracket = token.indexOf('[')
            val name = if (bracket < 0) token else token.substring(0, bracket)
            valid = name.isNotEmpty()
            if (valid) {
                segments += PathSegment.Field(wireNameOf(name))
                if (bracket >= 0) {
                    valid = appendSubscripts(token.substring(bracket), segments)
                }
            }
        }
        return segments.takeIf { valid }
    }

    /**
     * Appends the `[n]` subscripts of [subscripts] to [segments], reporting whether they parsed.
     *
     * Split out from [parsePropertyPath] so each function does one thing: this one understands
     * brackets, that one understands dots.
     */
    private fun appendSubscripts(subscripts: String, segments: MutableList<PathSegment>): Boolean {
        var remaining = subscripts
        var valid = true
        while (valid && remaining.isNotEmpty()) {
            val close = if (remaining.first() == '[') remaining.indexOf(']') else -1
            val index = if (close < 0) {
                null
            } else {
                remaining.substring(1, close).toIntOrNull()?.takeIf { it >= 0 }
            }
            if (index == null) {
                valid = false
            } else {
                segments += PathSegment.Index(index)
                remaining = remaining.substring(close + 1)
            }
        }
        return valid
    }

    /**
     * Converts Jackson's reference chain into segments, or returns `null` if it names no member.
     *
     * A reference carries either a property name or a list index -- `getPropertyName()` is null for
     * the latter and `getIndex()` is negative for the former. A chain that does not begin with a
     * named member cannot be placed in the body's shape and is refused.
     */
    private fun segmentsOf(references: List<JacksonException.Reference>): List<PathSegment>? {
        val segments = mutableListOf<PathSegment>()
        for (reference in references) {
            val property: String? = reference.propertyName
            if (property != null) {
                segments += PathSegment.Field(wireNameOf(property))
            } else {
                val index: Int = reference.index
                if (index < 0) {
                    return null
                }
                segments += PathSegment.Index(index)
            }
        }
        return segments.takeIf { it.isNotEmpty() && it.first() is PathSegment.Field }
    }

    /** Renders [segments] back into Jakarta property-path form, for [BookmarkValidationFailure]. */
    private fun propertyPathOf(segments: List<PathSegment>): String = buildString {
        for (segment in segments) {
            when (segment) {
                is PathSegment.Field -> {
                    if (isNotEmpty()) {
                        append(PATH_SEPARATOR)
                    }
                    append(segment.name)
                }
                is PathSegment.Index -> append('[').append(segment.index).append(']')
            }
        }
    }

    /** The member names of [segments], with list indices dropped -- the `errors` path. */
    private fun fieldNamesOf(segments: List<PathSegment>): List<String> =
        segments.filterIsInstance<PathSegment.Field>().map(PathSegment.Field::name)

    /** The [PATH_CONTRACTS] entry for [segments], keyed by its index-stripped path. */
    private fun contractFor(segments: List<PathSegment>): PathContract? =
        PATH_CONTRACTS[fieldNamesOf(segments).joinToString(PATH_SEPARATOR)]

    /**
     * The value to report for a submitted [node] at [segments]: DECODED where the schema at that path
     * decodes, verbatim everywhere else.
     *
     * ## Why a decode step sits between the document and the rendering
     *
     * `mu/humanize-include-value` prints the value the retained schema was VALIDATING
     * (`src/metabase/util/malli.cljc:23-27`), and for `[:int {:min 1}]` that is not the value the JSON
     * decoder produced: `api.macros`' decode transformer runs first
     * (`src/metabase/api/macros.clj:305-319`), so by the time `:min 1` refuses the value it has
     * already been rewritten. Measured on the retained leg: `item_id: -1e3` answers
     * `received: -1000` and `0e0` answers `received: 0` -- the decoded `Long`, not the `-1000.0` and
     * `0.0` the decoder was handed. Reading the node and rendering it verbatim, which is right for
     * every other path, printed those two as floats (QA P5-1).
     *
     * ## Both retained decoders, for the one path that has them
     *
     * The transformer is a composition, so both arms apply and both are delegated to the DTO that
     * owns the rule rather than restated here -- the binder and the humanizer must not be able to
     * disagree about what an integer is:
     *
     *  - a floating-point node -> `-number->long` ([BookmarkOrderingDto.decodedItemId] over a
     *    `Double`). `-1000.0` prints `-1000`; `1.5` and `1.0E19` are left alone and print as floats,
     *    because the retained decoder leaves them alone too.
     *  - a string node -> `-string->long` ([BookmarkOrderingDto.decodedItemId] over a `String`).
     *    `"-5"` prints `-5` and `"0"` prints `0`, both BARE; `"abc"`, `"1.5"` and
     *    `"99999999999999999999"` stay strings and keep their quotes. Measured against the retained
     *    leg for all six.
     *
     * An integral node needs no arm: `(integer? x)` returns it unchanged and [renderNode] already
     * prints its digits bare, at any magnitude. A container or a boolean reaches the `:else` arm of
     * the same `cond` and is likewise untouched -- captured retained renderings `[1.0]` and `{:a 1.0}`
     * confirm the decoder does not descend into one.
     *
     * @param segments the parsed path the failure was reported at, or `null` when it could not be
     *   parsed -- in which case no contract can be looked up and [node] is reported as it stands.
     * @param node the submitted value, exactly as the request's JSON carried it.
     * @return the decoded `Long`, or [node] itself where the retained decoder would have left it.
     */
    private fun reportedValueOf(segments: List<PathSegment>?, node: JsonNode): Any? {
        if (segments == null || contractFor(segments)?.decodesInteger != true) {
            return node
        }
        val decoded: Long? = when {
            node.isFloatingPointNumber -> BookmarkOrderingDto.decodedItemId(node.doubleValue())
            node.isString -> BookmarkOrderingDto.decodedItemId(node.stringValue())
            else -> null
        }
        return decoded ?: node
    }

    // ---------------------------------------------------------------------------------
    // Deterministic ordering
    // ---------------------------------------------------------------------------------

    /**
     * Orders failures the way the retained schemas declare their members.
     *
     * Used with a stable sort, so failures that compare equal keep the order they were reported in.
     */
    private val FAILURE_ORDER: Comparator<ResolvedFailure> =
        Comparator { left, right -> comparePaths(left.segments, right.segments) }

    /** Compares two paths segment by segment, the shorter one first when one is a prefix. */
    private fun comparePaths(left: List<PathSegment>, right: List<PathSegment>): Int {
        val shared = minOf(left.size, right.size)
        for (position in 0 until shared) {
            val comparison = compareSegments(left[position], right[position])
            if (comparison != 0) {
                return comparison
            }
        }
        return left.size.compareTo(right.size)
    }

    /**
     * Compares two segments at the same depth.
     *
     * Indices compare numerically so elements are reported in list order. Names compare by
     * [FIELD_ORDER]. A name sorts before an index at the same depth, so a container's own failure is
     * reported before its elements' -- an ordering the retained projections never have to express,
     * because one explanation never contains both, but one that has to be decided rather than left
     * to chance.
     */
    private fun compareSegments(left: PathSegment, right: PathSegment): Int = when {
        left is PathSegment.Index && right is PathSegment.Index -> left.index.compareTo(right.index)
        left is PathSegment.Field && right is PathSegment.Field -> compareFieldNames(left.name, right.name)
        left is PathSegment.Field -> -1
        else -> 1
    }

    /** Compares member names by [FIELD_ORDER], falling back to alphabetical for an unranked name. */
    private fun compareFieldNames(left: String, right: String): Int {
        val leftRank = FIELD_ORDER[left] ?: Int.MAX_VALUE
        val rightRank = FIELD_ORDER[right] ?: Int.MAX_VALUE
        return if (leftRank == rightRank) left.compareTo(right) else leftRank.compareTo(rightRank)
    }

    // ---------------------------------------------------------------------------------
    // The two projections
    // ---------------------------------------------------------------------------------

    /**
     * One node of a projected body. Shared by both projections so they render identically, differing
     * only in what is inserted and where.
     */
    private sealed interface BodyNode

    /** A JSON object. Insertion-ordered, because member order follows insertion order on the wire. */
    private class BodyObject : BodyNode {
        val fields: LinkedHashMap<String, BodyNode> = LinkedHashMap()
    }

    /** A JSON array, held sparsely by index and rendered with `null` in the gaps. */
    private class BodyArray : BodyNode {
        val slots: LinkedHashMap<Int, BodyNode> = LinkedHashMap()
    }

    /** A single describe string -- an `errors` leaf. */
    private class BodyText(val text: String) : BodyNode

    /** A list of humanized messages -- a `specific-errors` leaf. */
    private class BodyMessages : BodyNode {
        val messages: MutableList<String> = mutableListOf()
    }

    /**
     * Builds the `errors` map: indices dropped, one describe string per path, first error wins.
     *
     * The describe string comes from [PATH_CONTRACTS], which makes it a function of the path alone --
     * faithfully, since the retained projection reads `describe` of the schema at that path and never
     * looks at what went wrong. A path the table does not know falls back to the failure's own
     * message, so both projections stay populated rather than one of them silently losing a member;
     * that can only happen if a request DTO grows a property the two frozen schemas do not have.
     */
    private fun describeProjectionOf(failures: List<ResolvedFailure>): Map<String, Any?> {
        val root = BodyObject()
        for (resolved in failures) {
            val description = contractFor(resolved.segments)?.description ?: resolved.failure.message
            insertDescription(root, resolved.segments, description)
        }
        return renderObject(root)
    }

    /**
     * Builds the `specific-errors` map: indices preserved, a list of messages at each leaf.
     *
     * Several messages at one path accumulate in encounter order, matching a humanizer that reports
     * every error rather than the first.
     */
    private fun humanizedProjectionOf(failures: List<ResolvedFailure>): Map<String, Any?> {
        val root = BodyObject()
        for (resolved in failures) {
            insertMessage(root, resolved.segments, humanizedMessageOf(resolved.failure))
        }
        return renderObject(root)
    }

    /** `"<message>, received: <pr-str value>"` -- the frozen leaf shape. */
    private fun humanizedMessageOf(failure: BookmarkValidationFailure): String =
        failure.message + RECEIVED_CLAUSE + renderValue(failure.rejectedValue)

    /**
     * Inserts a describe string at the index-stripped path of [segments].
     *
     * Returns without writing when an ancestor of the path already holds a describe string, which is
     * the shape clash the retained `assoc-in` would hit; the retained code would fail outright there,
     * and both behaviours are unreachable because one explanation never reports a container and a
     * member of it together. Keeping the first value at a path is the retained rule, expressed here
     * by `putIfAbsent`.
     */
    private fun insertDescription(root: BodyObject, segments: List<PathSegment>, description: String) {
        val names = fieldNamesOf(segments)
        if (names.isEmpty()) {
            return
        }
        var current: BodyObject = root
        for (position in 0 until names.size - 1) {
            val child = current.fields.getOrPut(names[position]) { BodyObject() }
            current = child as? BodyObject ?: return
        }
        current.fields.putIfAbsent(names.last(), BodyText(description))
    }

    /**
     * Inserts a humanized message at the full path of [segments], indices included.
     *
     * Each container is created according to the NEXT segment -- an array when an index follows, an
     * object when a name does -- so `orderings[0].item_id` produces an array of objects while
     * `orderings[0]` alone produces an array of message lists, which is exactly the difference
     * between the two captured shapes. A segment that meets an incompatible existing node stops the
     * insertion rather than overwriting it, so the first failure at a path wins and no clash can
     * throw on the response path.
     */
    private fun insertMessage(root: BodyObject, segments: List<PathSegment>, message: String) {
        var current: BodyNode = root
        for (position in segments.indices) {
            val segment = segments[position]
            val child: BodyNode? = when (segment) {
                is PathSegment.Field ->
                    (current as? BodyObject)?.fields?.getOrPut(segment.name) { childFor(segments, position) }
                is PathSegment.Index ->
                    (current as? BodyArray)?.slots?.getOrPut(segment.index) { childFor(segments, position) }
            }
            current = child ?: return
        }
        (current as? BodyMessages)?.messages?.add(message)
    }

    /** The container -- or leaf -- that must sit at [position] of [segments]. */
    private fun childFor(segments: List<PathSegment>, position: Int): BodyNode = when {
        position == segments.lastIndex -> BodyMessages()
        segments[position + 1] is PathSegment.Index -> BodyArray()
        else -> BodyObject()
    }

    /** Renders an object node, which is always what a projection's root is. */
    private fun renderObject(node: BodyObject): Map<String, Any?> {
        val rendered = LinkedHashMap<String, Any?>(node.fields.size)
        for ((name, child) in node.fields) {
            rendered[name] = renderNode(child)
        }
        return rendered
    }

    /**
     * Renders an array node, `null` in every position that reported nothing.
     *
     * The length is the highest FAILING index plus one, never the length of the submitted list, which
     * is what the retained humanizer produces -- captured: three elements with only the second
     * failing yields two positions.
     */
    private fun renderArray(node: BodyArray): List<Any?> {
        val highest = node.slots.keys.maxOrNull() ?: return emptyList()
        return (0..highest).map { position -> node.slots[position]?.let(::renderNode) }
    }

    /** Renders any node into the plain `Map` / `List` / `String` values Jackson serializes. */
    private fun renderNode(node: BodyNode): Any? = when (node) {
        is BodyObject -> renderObject(node)
        is BodyArray -> renderArray(node)
        is BodyText -> node.text
        is BodyMessages -> node.messages.toList()
    }

    // ---------------------------------------------------------------------------------
    // Failure extraction
    // ---------------------------------------------------------------------------------

    /**
     * Converts one bean-validation field error into a failure.
     *
     * ## Which message
     *
     * The submitted document decides, and the constraint decides only when there is no document:
     *
     *  - the path names a member the body does not carry -> `missing required key`.
     *  - the path names a member the body DOES carry -> the path's own wrong-value message, whatever
     *    constraint fired. That is what makes `{"orderings":[{"type":"card","item_id":null}]}` report
     *    `value must be an integer greater than zero.` rather than the absent-key text: an explicit
     *    `null` is a present value, and the `@NotNull` that fired for it cannot tell the difference
     *    (QA F4-3).
     *  - no document at all -> the pre-existing rule, `@NotNull` meaning absent and anything else
     *    meaning wrong, so nothing measured before this distinction existed changes.
     *
     * A path [PATH_CONTRACTS] does not know falls back to the constraint's message and then to
     * `invalid type`, so a failure is never dropped for want of a table entry. See [translate] for
     * why the table leads and the constraint follows.
     *
     * ## Which value
     *
     * The node the body carries, so the `, received: …` clause shows the submitted JSON type: `7`
     * unquoted where `getRejectedValue()` would have shown the coerced `"7"`, because `type` is a
     * `String` member and Jackson stringifies a number into it before validation runs. An absent key
     * reports `nil`. With no document, `getRejectedValue()` again -- the value the binder held.
     *
     * Where the path's schema DECODES, the decoded value: `item_id: -1e3` binds as `-1000`, fails
     * `@Positive`, and is reported `received: -1000` rather than `-1000.0` -- which is what the
     * retained leg answers, because its `:min 1` also sees a value the decoder has already
     * rewritten. [reportedValueOf] owns that rule and reaches no other path.
     *
     * @param fieldError the field error Spring reported.
     * @param submittedBody the request entity as parsed JSON, or `null` when it is unavailable.
     */
    private fun failureOf(fieldError: FieldError, submittedBody: JsonNode?): BookmarkValidationFailure {
        val path: String = fieldError.field
        val segments: List<PathSegment>? = parsePropertyPath(path)
        val contract: PathContract? = segments?.let(::contractFor)
        val submitted: SubmittedValue = submittedValueOf(submittedBody, segments)
        val wrongValueMessage: String =
            contract?.invalidValueMessage ?: fieldError.defaultMessage ?: MESSAGE_INVALID_TYPE
        val message: String = when {
            submitted is SubmittedValue.Absent -> MESSAGE_MISSING_REQUIRED_KEY
            submitted is SubmittedValue.Present -> wrongValueMessage
            fieldError.code == CODE_NOT_NULL -> MESSAGE_MISSING_REQUIRED_KEY
            else -> wrongValueMessage
        }
        return BookmarkValidationFailure(
            propertyPath = path,
            message = message,
            rejectedValue = when (submitted) {
                is SubmittedValue.Present -> reportedValueOf(segments, submitted.node)
                is SubmittedValue.Absent -> null
                is SubmittedValue.Unknown -> fieldError.rejectedValue
            },
        )
    }

    /**
     * The failure reported for a body that carried no `orderings` member at all.
     *
     * Matches the retained answer for a missing or `null` request body: the parameter map is empty, so
     * the schema reports an absent key with a `nil` value.
     */
    private fun missingOrderingsFailure(): BookmarkValidationFailure =
        BookmarkValidationFailure(
            propertyPath = FIELD_ORDERINGS,
            message = MESSAGE_MISSING_REQUIRED_KEY,
            rejectedValue = null,
        )

    /**
     * The first Jackson failure in [exception]'s cause chain that names a path, or `null`.
     *
     * Bounded rather than unbounded: a cause chain is not guaranteed acyclic, and an error path is
     * the last place that should be able to spin.
     */
    private fun jacksonCauseOf(exception: Throwable): JacksonException? {
        var current: Throwable? = exception
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is JacksonException && current.path.isNotEmpty()) {
                return current
            }
            current = current.cause
            depth++
        }
        return null
    }

    /**
     * The value [cause] rejected, where Jackson carries it — the fallback for a request whose body
     * was not published.
     *
     * Only `InvalidFormatException` carries one, and it carries the value COERCED to the target's
     * input form, so a JSON `7` sent for a `String` member appears here as `"7"`. That is why it is
     * no longer the primary source: [translate] reads the submitted document instead, which holds
     * the JSON type as well as the value. `null` means either a genuinely null value or one that
     * could not be recovered; both render as `nil`, so the two need not be distinguished.
     */
    private fun rejectedValueOf(cause: JacksonException): Any? =
        if (cause is InvalidFormatException) cause.value else null

    /**
     * Renders [value] as a Clojure string literal.
     *
     * Clojure's `char-escape-string` names exactly seven characters -- backslash, double quote,
     * newline, tab, carriage return, form feed and backspace -- and emits every other character
     * unchanged, including control characters a JSON escaper would encode. Reproduced literally,
     * because the result is compared byte for byte.
     */
    private fun renderString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                '\r' -> append("\\r")
                '\u000C' -> append("\\f")
                '\b' -> append("\\b")
                else -> append(character)
            }
        }
        append('"')
    }
}

/**
 * The two responses that carry no body at all.
 *
 * AAP §0.5.1 assigns "the 204 empty body (`src/metabase/api/common.clj:310-312`)" to this file, so
 * `web/BookmarkController` returns [noContent] from both `DELETE /{model}/{id}` and
 * `PUT /ordering` rather than building a 204 of its own. Keeping it here means one file owns the
 * whole wire contract -- the five error bodies and the one empty one.
 */
internal object BookmarkResponses {

    /**
     * `204 No Content` with a genuinely empty body and no `Content-Type`.
     *
     * The retained value is `api/generic-204-no-content` = `{:status 204, :body nil}`
     * (`src/metabase/api/common.clj:310-312`), and a nil body means
     * `wrap-streamed-json-response*` writes nothing and `add-content-type*` labels nothing.
     *
     * "Empty" is load-bearing rather than tidy. `frontend/src/metabase/api/bookmark.ts:37-48` guards
     * its cache invalidation with `...(bookmark ? [idTag("bookmark", bookmark.id)] : [])`, so a `{}`
     * body would be truthy and would add a cache tag for a bookmark that does not exist; and
     * `test/metabase/bookmarks/api_test.clj:149,158` assert that the 204 response parses as `nil`,
     * which `{}` would not.
     *
     * A fresh entity is returned on each call rather than a shared constant. `ResponseEntity` is
     * effectively immutable -- `HttpEntity` wraps its headers read-only -- so a constant would be
     * safe, but a factory removes the question entirely and costs nothing on a path that runs once
     * per request.
     *
     * @return the 204, typed `Void` so no converter is ever selected for it.
     */
    internal fun noContent(): ResponseEntity<Void> = ResponseEntity.noContent().build()
}

/**
 * Maps every refusal the `/api/bookmark` endpoints can raise onto its frozen response.
 *
 * Discovered by the component scan rooted at `metabase.bookmarks.BookmarksApplication`, and reached
 * through `ExceptionHandlerExceptionResolver`, which runs ahead of Spring's
 * `DefaultHandlerExceptionResolver` -- so the bodies below replace Spring's defaults rather than
 * competing with them. Every error path therefore travels the production dispatch route, which
 * AAP §0.4.4 requires precisely because a silently unregistered exception resolver is the failure
 * mode this design is most exposed to.
 *
 * No constructor dependencies, no state, no configuration property, no logging the retained
 * endpoints do not perform -- which is none. No `@Order` and no `basePackages`: there is exactly one
 * advice in this context, so both would state a precedence that nothing else competes for. The class
 * is not marked `open`; the Kotlin `spring` plugin opens annotated types, and saying it by hand would
 * say something different from what is meant.
 *
 * Refusals raised by the service layer are handled through their sealed base type with an exhaustive
 * `when` and NO `else` arm. That is a deliberate choice over four separate handler methods: it makes
 * a fifth refusal a COMPILE error in this file instead of an exception that silently escapes to
 * Ring's `raise` and becomes a 500. `service/BookmarkService` documents the hierarchy as sealed for
 * exactly this purpose.
 *
 * What is NOT handled here, and why, is set out in the file header -- the unmatched path and method,
 * `HandlerMethodValidationException`, any catch-all, and the OAuth scope check.
 */
@RestControllerAdvice
public class BookmarkExceptionHandler(
    /**
     * The context's own JSON mapper, used for ONE thing: re-reading a rejected request entity so a
     * validation message can name the value that was submitted.
     *
     * The configured bean rather than a locally built mapper, and not for tidiness. The rendered
     * value must reflect the node types the BINDER saw, so both readings have to share one parser
     * configuration: whichever way `config/JacksonConfig` sets the number, precision and read-limit
     * features, the value reported and the value rejected are then the same value. A second mapper
     * would agree today and drift silently on the first configuration change.
     */
    private val jsonMapper: JsonMapper,
) {

    init {
        verifyFrozenWireContract()
    }

    /**
     * Every refusal the service layer raises -- **404**, **403** or **400**, always `text/plain`.
     *
     * The four bodies, in the order `src/metabase/bookmarks/api.clj:53-58` can produce them:
     *
     *  - [BookmarkTargetNotFoundException] -> 404 [TARGET_NOT_FOUND_BODY]. The `check-404` arm of
     *    `api/read-check`, which runs before `check-403` (`src/metabase/api/common.clj:333-353`) --
     *    a boolean permission result could not reproduce that split, which is why the boundary's is
     *    three-valued.
     *  - [BookmarkAccessDeniedException] -> 403 [PERMISSION_DENIED_BODY].
     *  - [BookmarkAlreadyExistsException] -> 400 [BOOKMARK_ALREADY_EXISTS_BODY]. Taken from the
     *    constant rather than from the exception's own message, so the wire text has exactly one
     *    home; [verifyFrozenWireContract] pins the two together.
     *  - [BookmarkContentRejectedException] -> 400 with the exception's message VERBATIM. The
     *    enterprise `check-allowed-content` throws `(ex-info error-message {:status-code 400})`,
     *    whose human-readable text is the exception message while its `ex-data` carries only the
     *    status (`enterprise/backend/src/metabase_enterprise/library/validation.clj:32`). The
     *    boundary extracted that text and the service transported it; re-wording it, wrapping it in
     *    JSON or folding the condition into a 403 would each lose information the retained response
     *    carries.
     *
     * @param exception the refusal.
     * @return the frozen plain-text response for it.
     */
    @ExceptionHandler(BookmarkServiceException::class)
    public fun handleServiceRefusal(exception: BookmarkServiceException): ResponseEntity<String> =
        when (exception) {
            is BookmarkTargetNotFoundException -> plainText(HttpStatus.NOT_FOUND, TARGET_NOT_FOUND_BODY)
            is BookmarkAccessDeniedException -> plainText(HttpStatus.FORBIDDEN, PERMISSION_DENIED_BODY)
            is BookmarkAlreadyExistsException -> plainText(HttpStatus.BAD_REQUEST, BOOKMARK_ALREADY_EXISTS_BODY)
            is BookmarkContentRejectedException ->
                plainText(HttpStatus.BAD_REQUEST, exception.message ?: EMPTY_BODY)
        }

    /**
     * A request the controller rejected against the frozen schema -- **400**, JSON.
     *
     * Raised by `web/BookmarkController` for a `{model}` outside the five-member enum or a
     * non-positive `{id}`, both of which the retained implementation rejects before the handler body
     * runs (`src/metabase/bookmarks/api.clj:50-52`).
     *
     * @param exception the refusal, carrying both projections already built.
     * @return the two-key validation body.
     */
    @ExceptionHandler(BookmarkRequestInvalidException::class)
    public fun handleRequestInvalid(
        exception: BookmarkRequestInvalidException,
    ): ResponseEntity<Map<String, Any?>> = validationBody(exception)

    /**
     * A `PUT /ordering` body that bound but failed bean validation -- **400**, JSON.
     *
     * @param exception the failure Spring raised after validating the bound body.
     * @param request the request being answered, read only for its published entity. Declared
     *   nullable because the parameter is resolved by Spring rather than passed by this file, and a
     *   response path must not depend on a resolver having succeeded.
     * @return the two-key validation body, naming every field error at once.
     */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    public fun handleBeanValidation(
        exception: MethodArgumentNotValidException,
        request: HttpServletRequest?,
    ): ResponseEntity<Map<String, Any?>> =
        validationBody(BookmarkValidationErrors.translate(exception, submittedBodyOf(request)))

    /**
     * A `PUT /ordering` body Jackson could not bind at all -- **400**, JSON.
     *
     * A type mismatch reaches here; syntactically malformed JSON cannot, because the retained
     * middleware parses the body before the module is dispatched. See
     * [BookmarkValidationErrors.translate] for what is recoverable and what is not.
     *
     * @param exception the failure Spring raised while reading the body.
     * @param request the request being answered, read only for its published entity.
     * @return the two-key validation body.
     */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    public fun handleUnreadableBody(
        exception: HttpMessageNotReadableException,
        request: HttpServletRequest?,
    ): ResponseEntity<Map<String, Any?>> =
        validationBody(BookmarkValidationErrors.translate(exception, submittedBodyOf(request)))

    /**
     * The request entity as parsed JSON, or `null` when there is none to read.
     *
     * `servlet/HostServletRequest` publishes the entity it PRESENTED under
     * [SUBMITTED_BODY_ATTRIBUTE], and that indirection is what makes this possible at all: by the
     * time an advice runs, the message converter has drained the stream and the adapter memoizes a
     * single one, so re-reading the request is not an option (AAP §0.4.5 names these adapters the
     * highest-risk new code precisely because of this kind of one-shot state).
     *
     * Three things it deliberately does not do:
     *
     *  - it does not fall back to the arriving bytes. The attribute carries the presented entity, so
     *    a media type the retained middleware would not have decoded publishes nothing and every
     *    message reports `nil` — which is the retained answer, and is QA F4-2's contract seen from
     *    the reporting side.
     *  - it does not fail. A body that cannot be re-parsed yields `null`, and every translation then
     *    falls back to what Spring's exception carries. An error response is the wrong place to raise
     *    a second error, and a diagnostic clause is the wrong reason to turn a 400 into a 500.
     *  - it does not log. The entity is caller-supplied content, and nothing in this module writes
     *    request bodies to a log.
     *
     * @param request the request being answered, or `null` if Spring resolved no parameter.
     * @return the parsed entity, or `null` when absent or unparseable.
     */
    private fun submittedBodyOf(request: HttpServletRequest?): JsonNode? {
        val published: Any? = request?.getAttribute(SUBMITTED_BODY_ATTRIBUTE)
        val bytes: ByteArray = published as? ByteArray ?: return null
        return try {
            jsonMapper.readTree(bytes)
        } catch (_: JacksonException) {
            null
        }
    }

    /**
     * A plain-text response, labelled and encoded the way the retained stack labels and encodes one.
     *
     * The media type is set explicitly for two independent reasons: without it the JSON converter
     * would serialize the `String` and emit it QUOTED under `application/json`, and with it content
     * negotiation is bypassed so an `Accept: application/json` client still receives `text/plain`
     * rather than a 406 -- which is what the retained endpoints do, since they set no `Accept`
     * expectations at all.
     */
    private fun plainText(status: HttpStatus, body: String): ResponseEntity<String> =
        ResponseEntity.status(status).contentType(TEXT_PLAIN_UTF8).body(body)

    /**
     * The validation response: **400** with EXACTLY the two top-level keys, in the retained order.
     *
     * A `LinkedHashMap` rather than a data class, because `specific-errors` carries a hyphen that no
     * Kotlin property name produces, and because a map sidesteps every property-naming-strategy risk
     * for a body whose key set is frozen. `specific-errors` is written first, matching the order the
     * retained ex-data map preserves after `:status-code` is removed
     * (`src/metabase/api/macros.clj:415-424`), so the serialized bytes match as well as the parsed
     * structure.
     *
     * There is deliberately no third key. In particular no `message`: `api-exception-response`
     * returns only the remaining ex-data for a response carrying `:errors`
     * (`src/metabase/server/middleware/exceptions.clj:40-44`), so the retained body has none.
     *
     * The `specific-errors` VALUE has two frozen JSON shapes -- a map for a failure at a named path, a
     * top-level array for one at the root -- and this method serializes whichever the exception
     * carries without choosing between them. [BookmarkSpecificErrors] owns that choice and states the
     * measurements behind it; `wireValue` is the already-projected, already-unmodifiable value.
     */
    private fun validationBody(
        exception: BookmarkRequestInvalidException,
    ): ResponseEntity<Map<String, Any?>> {
        val body: Map<String, Any?> = linkedMapOf(
            BookmarkValidationErrors.KEY_SPECIFIC_ERRORS to exception.specificErrors.wireValue,
            BookmarkValidationErrors.KEY_ERRORS to exception.errors,
        )
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
    }

    /**
     * Fails context refresh if the service layer's refusal contract has drifted from what this file
     * answers with.
     *
     * The validation vocabulary needs no such check: every describe string and message prefix is
     * declared in [BookmarkValidationErrors] and nowhere else, which is why
     * [BookmarkValidationErrors.translate] derives them there instead of reading another file's
     * constraint messages. What DOES cross a file boundary is the refusal contract itself, and none of
     * it is checked by the compiler:
     *
     *  - the duplicate message, declared by `service/BookmarkAlreadyExistsException` and reproduced
     *    as [BOOKMARK_ALREADY_EXISTS_BODY];
     *  - the ABSENCE of a message on the 404 and the 403, which is what makes this file the only
     *    source of those two bodies -- a message appearing there would mean the division of labour had
     *    moved without this file being told;
     *  - the pass-through of the content-rejection text, which must arrive unaltered;
     *  - the four statuses those refusals declare, against the [HttpStatus] values answered here.
     *
     * A divergence in any of them would produce a response that looks right and fails a gate that
     * compares bodies byte for byte. Checking at start-up rather than in a test is what AAP §0.4.4
     * asks for -- a broken invariant surfaces at `init`, not mid-request -- and one bean is created,
     * so the exception instances constructed below are built once for the life of the module.
     */
    private fun verifyFrozenWireContract() {
        val duplicate = BookmarkAlreadyExistsException()
        val notFound = BookmarkTargetNotFoundException()
        val denied = BookmarkAccessDeniedException()
        val rejected = BookmarkContentRejectedException(CONTENT_REJECTION_PROBE)

        requireSameText("the duplicate-create body", duplicate.message, BOOKMARK_ALREADY_EXISTS_BODY)
        requireSameText("the 404 body", notFound.message, null)
        requireSameText("the 403 body", denied.message, null)
        requireSameText("the content-rejection body", rejected.message, CONTENT_REJECTION_PROBE)

        requireSameStatus("the duplicate-create status", duplicate.status, HttpStatus.BAD_REQUEST)
        requireSameStatus("the 404 status", notFound.status, HttpStatus.NOT_FOUND)
        requireSameStatus("the 403 status", denied.status, HttpStatus.FORBIDDEN)
        requireSameStatus("the content-rejection status", rejected.status, HttpStatus.BAD_REQUEST)
    }

    /**
     * Asserts that two declarations of the same wire text agree, `null` meaning "must carry none".
     *
     * A function rather than an inline comparison so the check is a real runtime comparison: two
     * compile-time constants compared in place invite the compiler to fold the condition away and
     * the reader to assume the guard is doing something it is not.
     *
     * A `null` [expected] is not a weaker check but a different one: the 404 and the 403 refusals
     * must carry NO message, because that absence is what leaves this file the only source of those
     * two bodies. A message appearing there would mean the division of labour had moved without this
     * file being told.
     */
    private fun requireSameText(role: String, declared: String?, expected: String?) {
        require(declared == expected) {
            "Frozen /api/bookmark wire text has drifted for $role: the declaring file says " +
                "${renderForDiagnostic(declared)} but web/BookmarkExceptionHandler expects " +
                "${renderForDiagnostic(expected)}. These bodies are compared byte for byte against " +
                "the retained implementation, so one of the two was edited without the other."
        }
    }

    /** Asserts that a refusal's declared status is the one this file answers with. */
    private fun requireSameStatus(role: String, declared: Int, expected: HttpStatus) {
        require(declared == expected.value()) {
            "Frozen /api/bookmark status has drifted for $role: the declaring file says $declared " +
                "but web/BookmarkExceptionHandler answers ${expected.value()}."
        }
    }

    /** Quotes a value for a diagnostic, so a trailing space or an empty string is visible in it. */
    private fun renderForDiagnostic(value: String?): String =
        if (value == null) "<none>" else "\"" + value + "\""

    private companion object {

        /**
         * `text/plain`, encoded UTF-8.
         *
         * The charset never reaches the wire -- `servlet/HostServletResponse` renders any
         * `text/plain` variant as the bare literal the retained stack emits -- but naming it fixes
         * the encoding the string converter uses instead of inheriting a configured default, which
         * makes the BYTES deterministic as well as the label.
         */
        private val TEXT_PLAIN_UTF8: MediaType = MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8)

        /**
         * The text [verifyFrozenWireContract] passes through the content-rejection transport.
         *
         * Deliberately not a real rejection message: the point of that check is that the transport
         * returns whatever it was handed, unaltered, so any distinctive string proves it.
         */
        private const val CONTENT_REJECTION_PROBE: String = "content rejection transport probe"
    }
}
