/*
 * backend/bookmarks/src/main/kotlin/metabase/bookmarks/web/BookmarkController.kt
 *
 * The HTTP surface of the ported module: the four `api.macros/defendpoint` routes of
 * `src/metabase/bookmarks/api.clj` expressed as four Spring WebMVC handler methods, and nothing
 * else.
 *
 * This is a FIDELITY PILOT (AAP §0.1). The public REST contract is FROZEN -- AAP §0.2.4 freezes
 * "paths, methods, status codes, JSON key names, key presence and absence, error bodies, and the
 * OAuth scope check", and §0.9.2 records "break the public REST/OpenAPI contract for
 * `/api/bookmark`" among the MUST-NOTs. `frontend/` is out of scope, so
 * `frontend/src/metabase/api/bookmark.ts` is a fixed consumer that must keep working against an
 * unchanged contract. An "improvement" made here is a gate failure rather than a contribution.
 *
 * ## The path patterns are RELATIVE, and that is the single most dangerous detail in this file
 *
 * The retained route map dispatches on the first path segment and REWRITES the request's path to
 * the remainder before calling the handler: `-route-map-handler` does
 * `(assoc request :path-info rest-of-path)` (`src/metabase/api/util/handlers.clj:18-25`), and
 * `split-path` returns `[prefix "/"]` when there is no second slash (`:12-16`). So the module never
 * sees the `/api/bookmark` prefix at all:
 *
 * | Request                        | What this controller matches against |
 * |--------------------------------|--------------------------------------|
 * | `GET /api/bookmark`            | `/`                                  |
 * | `GET /api/bookmark/`           | `/`                                  |
 * | `PUT /api/bookmark/ordering`   | `/ordering`                          |
 * | `POST /api/bookmark/card/42`   | `/card/42`                           |
 * | `DELETE /api/bookmark/card/42` | `/card/42`                           |
 *
 * `servlet/HostServletRequest` presents that as a servlet mapped at the root path wildcard --
 * slash-star, spelled out because the digraph would open a nested block comment here:
 * `contextPath` and `servletPath` are both the empty string, and `requestURI` and `pathInfo` are the
 * prefix-relative path.
 * Writing the mappings against the absolute `/api/bookmark/...` form would produce **404 on every
 * endpoint**, which is why `BookmarkControllerTest` asserts all four resolve through
 * `DispatcherServlet.service` rather than inferring it from a passing request (AAP §0.7.4, §0.4.4).
 *
 * The four patterns are published as [BOOKMARK_OPERATIONS] so a test can pin them against the
 * operation list `metabase.bookmarks.BookmarksModule` publishes for the host's scope guard. That
 * cross-check is not decoration: the guard applies `ensure-scopes-checked` only to a request whose
 * method and relative path MATCH a published operation, so a pattern edited here and not there
 * would silently stop enforcing the OAuth scope check for that operation -- which AAP §0.9.3 calls
 * out as the one MUST-NOT the original request could not have anticipated.
 *
 * ## Trailing slashes are deliberately unmatched
 *
 * Spring's `PathPatternParser` does not match an optional trailing separator, and neither does the
 * retained `compojure` route, so `POST /api/bookmark/card/42/` matches nothing in either leg and
 * becomes the host's unmatched-path answer. Trailing-slash matching is therefore NOT enabled here;
 * turning it on would change observable behaviour for one leg only. Two neighbouring cases fall out
 * of `PathPattern` semantics and agree with the retained leg for the same reason: a capture variable
 * requires at least one character, so `/{model}/{id}` rejects `//42` and `/card/`; and a two-segment
 * pattern rejects the three segments of `/card/1/2`.
 *
 * ## What this file may touch
 *
 *  - Exactly ONE interop type: [TargetKind]. The allow-list of eight SPI types also carries
 *    `ModuleHandler`, `HostServices`, `HostRequest`, `HostResponse`, `BoundaryFacade`,
 *    `AccessResult` and `ContentCheck`; this file needs none of them, and identity and
 *    authorization are the service layer's business through the boundary facade (AAP §0.9.2). The
 *    gate is `:bookmarks:verifySeamBytecode`, which reads the constant pool of every compiled class
 *    and so catches an import, a fully-qualified reference, a type used only as a local and a method
 *    signature alike; `:bookmarks:verifySeamStringLiterals` covers the reflective equivalent
 *    (AAP §0.2.4).
 *  - No type from the retained runtime, in code or in a string literal. The module's Gradle
 *    configurations exclude that runtime entirely, so one could not be compiled here even by
 *    accident. Namespace and line citations therefore appear in comments, which is where they
 *    belong.
 *  - No persistence type, no `DataSource`, no repository. One collaborator, injected through the
 *    constructor (AAP §0.4.5), which is what lets `BookmarkControllerTest` substitute a fake service
 *    and run the whole dispatch with no database.
 *  - No servlet type, no response header, no direct write to the response. `add-security-headers*`
 *    merges as `(merge security-headers handler-headers cors-headers)`
 *    (`src/metabase/server/middleware/security.clj`), so a handler header WINS -- a stray
 *    `Cache-Control`, `Vary` or `X-` header would silently override the retained value and fail the
 *    header comparison of AAP §0.10.2. `servlet/HostServletResponse` owns the exact `Content-Type`
 *    rendering; the only decision made here is the body's TYPE.
 *
 * ## Synchronous dispatch is a contract, not an implementation detail
 *
 * Every permission decision downstream of these methods reads a thread-local dynamic binding
 * established per request by the retained session middleware, so **no work here may leave the
 * calling thread** (AAP §0.2.4, §0.7.3): no executor, no thread pool, no `CompletableFuture`, no
 * `Callable`, no `DeferredResult`, no coroutine and no `suspend` function. Leaving the thread does
 * not throw and does not fail to compile -- it silently loses the acting principal and answers as
 * it would for an anonymous caller. `servlet/HostServletRequest` reports
 * `isAsyncSupported() == false` and throws from `startAsync`, so an asynchronous return type here
 * would fail at runtime rather than at compile time.
 *
 * ## What is deliberately NOT here
 *
 *  - **No class-level `@RequestMapping`.** The prefix is already stripped; adding `/api/bookmark`
 *    or `/bookmark` would 404 everything.
 *  - **No regex inside a path variable.** `PathPattern` would accept `{id:[1-9][0-9]*}`, and the
 *    retained route does constrain both parameters that way -- but the party that must decline a
 *    non-conforming request is `metabase.bookmarks.BookmarksModule`, whose ownership test is what
 *    lets the host answer its own 404 (`backend/bookmarks/PARITY.md` §10.8). Repeating the
 *    constraint here would move the decision into the framework, whose answer for an unmatched
 *    pattern is a 404 of its own making, and would take away the only way to exercise the retained
 *    validation envelope this file ports -- see [BookmarkController.validatedTargetOf].
 *  - **No `try`/`catch` around a service call and no `@ExceptionHandler` method.** Every refusal
 *    travels to `BookmarkExceptionHandler`, the one `@RestControllerAdvice` in this context, so the
 *    error wire format has exactly one home and every error path travels the production dispatch
 *    route (AAP §0.4.4).
 *  - **No authentication check, no 401 handling and no scope check.** `+auth`
 *    (`src/metabase/api/routes/common.clj`) and the host's `ScopeGuard` sit outside the module and
 *    own those, including the scope refusal's own body.
 *  - **No OpenAPI annotation.** The specification is supplied by `config/OpenApiDescriptors` and
 *    returned through the module's `openApiSpec`; springdoc is not a dependency.
 *  - **No `@InitBinder`, no validation group, no `@CrossOrigin`, no `@ResponseStatus`.**
 *  - **No pagination, filtering, sorting, de-duplication or caching.** AAP §0.9.4 states that no
 *    performance improvement is expected, required or claimed, and any behavioural change fails the
 *    parity gates.
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that,
 * and AAP §0.8 and §0.11.2 record it independently -- so no rule governs this file and none is
 * invented here. What binds instead is the AAP, and the absence of rules is not licence to lower
 * the bar: explicit types on every declaration, KDoc on every one naming the retained line it
 * ports, no wildcard import, no reflection, no `!!`, no `lateinit`, no mutable state in a singleton
 * shared across request threads, and not one status code, body or check that the baseline does not
 * already produce.
 */

package metabase.bookmarks.web

import jakarta.validation.Valid
import metabase.bookmarks.service.BookmarkService
import metabase.bookmarks.service.BookmarkTargets
import metabase.bookmarks.web.dto.BookmarkResultDto
import metabase.bookmarks.web.dto.BookmarkRowDto
import metabase.bookmarks.web.dto.ReorderRequest
import metabase.compat.TargetKind
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

// =====================================================================================
// Route patterns
// =====================================================================================
//
// Declared as top-level constants -- the convention `BookmarkExceptionHandler` already sets in
// this package for wire content -- rather than inline in the annotations, so each pattern is
// written once and [BOOKMARK_OPERATIONS] is derived from the same strings the mappings use.
// `const` is required: an annotation argument must be a compile-time constant.

/**
 * The list endpoint's pattern: the prefix-relative root.
 *
 * `split-path` collapses both `/api/bookmark` and `/api/bookmark/` to this single form
 * (`src/metabase/api/util/handlers.clj:12-16`), which is why one pattern covers both requests.
 */
internal const val BOOKMARK_LIST_PATH: String = "/"

/**
 * A defensive second pattern for the list endpoint: the empty relative path.
 *
 * Unreachable through the retained route map, which never hands over a path that is not
 * `"/"`-prefixed, and mapped anyway so the endpoint cannot 404 on an equivalent spelling if the
 * module is ever dispatched by something with a different normalization. It adds no request the
 * retained leg would answer differently: a caller cannot express it over HTTP, because
 * `GET /api/bookmark` already arrives as [BOOKMARK_LIST_PATH].
 */
internal const val BOOKMARK_LIST_PATH_ALIAS: String = ""

/** The ordering endpoint's pattern. Ports `src/metabase/bookmarks/api.clj:80`. */
internal const val BOOKMARK_ORDERING_PATH: String = "/ordering"

/**
 * The create and delete endpoints' shared pattern.
 *
 * Ports the `"/:model/:id"` route of `src/metabase/bookmarks/api.clj:48` and `:64`. Both segments
 * are captured as raw strings and validated in this file -- see [BookmarkController.createBookmark].
 */
internal const val BOOKMARK_ITEM_PATH: String = "/{model}/{id}"

/** Name of the `{model}` capture in [BOOKMARK_ITEM_PATH]. */
internal const val BOOKMARK_MODEL_VARIABLE: String = "model"

/** Name of the `{id}` capture in [BOOKMARK_ITEM_PATH]. */
internal const val BOOKMARK_ID_VARIABLE: String = "id"

/**
 * The four operations this controller serves, each as `"<METHOD> <relative-path-pattern>"`.
 *
 * The canonical list, derived from the very constants the mappings are annotated with, so it cannot
 * drift from what Spring actually maps. It exists for one purpose: `BookmarkControllerTest` asserts
 * it equals the operation list `metabase.bookmarks.BookmarksModule` publishes, whose own copy is
 * private to that class and is what the host's scope guard matches a request against. A pattern
 * changed in one file and not the other would otherwise leave the OAuth scope check silently
 * unapplied for that operation (AAP §0.9.3, §0.5.2), which is a security regression no functional
 * test would notice.
 *
 * Order matches the declaration order of the retained endpoints
 * (`src/metabase/bookmarks/api.clj:37`, `:48`, `:64`, `:80`). [BOOKMARK_LIST_PATH_ALIAS] is
 * deliberately absent: it is a defensive spelling of the same operation, not a fifth one, and the
 * guard's list names operations.
 */
internal val BOOKMARK_OPERATIONS: List<String> = listOf(
    "GET $BOOKMARK_LIST_PATH",
    "POST $BOOKMARK_ITEM_PATH",
    "DELETE $BOOKMARK_ITEM_PATH",
    "PUT $BOOKMARK_ORDERING_PATH",
)

/**
 * The smallest accepted `{id}`, from `ms/PositiveInt` = `[:int {:min 1, …}]`
 * (`src/metabase/util/malli/schema.clj:138-146`).
 */
private const val MINIMUM_ITEM_ID: Long = 1L

/**
 * The four `/api/bookmark` endpoints.
 *
 * One handler per retained `defendpoint`, in the order that namespace declares them:
 * [listBookmarks] (`src/metabase/bookmarks/api.clj:37-42`), [createBookmark] (`:48-58`),
 * [deleteBookmark] (`:64-74`) and [reorderBookmarks] (`:80-87`).
 *
 * Discovered by the component scan rooted at `metabase.bookmarks.BookmarksApplication`, whose
 * `@SpringBootApplication` package encloses this one, so no explicit registration exists or is
 * needed. The class is not marked `open`: the Kotlin `spring` plugin opens `@RestController` types
 * for CGLIB proxying, and writing it by hand would say something different from what is meant.
 *
 * ## One collaborator, and why it is exactly one
 *
 * [bookmarkService] arrives through the constructor and is the only thing this class holds
 * (AAP §0.4.5). There is no boundary facade, no `DataSource`, no repository and no persistence type
 * here: identity, authorization and every statement belong to the service and repository layers.
 * That single substitutable dependency is what makes `BookmarkControllerTest` able to boot the real
 * context, dispatch through the real `DispatcherServlet` and assert the real error mapping with no
 * database at all -- so no field injection, no `@Autowired` setter and no service lookup belongs
 * here.
 *
 * The class holds no other state. It is a singleton reached concurrently from many request threads,
 * so a mutable field would be a data race; the only per-request values are method locals.
 *
 * @param bookmarkService the four ported operations. Injected, never constructed.
 */
@RestController
public class BookmarkController(
    private val bookmarkService: BookmarkService,
) {

    /**
     * `GET /api/bookmark` -- every bookmark of the calling user, at **200**.
     *
     * Ports `src/metabase/bookmarks/api.clj:37-42`, whose whole body is one call to
     * `bookmarks-for-user` with the caller's current-user id.
     *
     * ## The empty case is `[]` at 200, and that is asserted rather than assumed
     *
     * Returning the list directly from a `@RestController` serializes a JSON array, and an empty
     * list serializes as `[]` -- never `null`, never a 204, never an envelope object.
     * `test/metabase/bookmarks/api_test.clj:48-50` asserts an empty result at status 200, and
     * `:136-139`, `:183-184`, `:203-204`, `:222-223` and `:242-243` assert the same after every
     * item has been archived or removed. The fixed frontend consumer defaults the response to `[]`
     * when providing cache tags (`frontend/src/metabase/api/bookmark.ts:23`), so a `null` body would
     * not merely differ -- it would be read as a list by a consumer that cannot be changed.
     *
     * ## Row order is the response, and nothing here may touch it
     *
     * The order is decided by the SQL -- `ORDER BY bookmark_ordering.ordering, created_at DESC`,
     * with a NULL position that differs by engine on purpose
     * (`src/metabase/bookmarks/models/bookmark.clj:172-177`) -- and AAP §0.10.2 compares row order
     * by direct equality. The service's list is therefore returned as it arrives: not sorted, not
     * filtered, not de-duplicated, not paged. Archived items are excluded by the query's `WHERE`
     * clause (`:163-166`), not here.
     *
     * ## Key presence is observable behaviour
     *
     * `normalize-bookmark-result` drops nil values (`:46-70`), and the retained tests assert on the
     * PRESENCE of keys rather than their values: `api_test.clj:29` and `:31` require `display` and
     * `type` to be present on a card bookmark. `config/JacksonConfig` reproduces that with
     * `JsonInclude.NON_NULL`, so this method returns the DTOs untouched -- no re-mapping, no
     * re-serialization and no `Map` projection, any of which would move that decision out of the one
     * place that owns it.
     *
     * No permission check: the request asked for enforcement on read and the retained endpoint has
     * none, the query being scoped by `user_id`. AAP §0.9.3 C-7 resolves that as fidelity wins.
     *
     * @return the caller's bookmarks, in the query's order; empty when they have none.
     */
    @GetMapping(value = [BOOKMARK_LIST_PATH, BOOKMARK_LIST_PATH_ALIAS])
    public fun listBookmarks(): List<BookmarkResultDto> = bookmarkService.listBookmarks()

    /**
     * `POST /api/bookmark/{model}/{id}` -- bookmark a target for the calling user, at **200**.
     *
     * Ports `src/metabase/bookmarks/api.clj:48-58`. **200 and not 201**: the retained endpoint
     * answers with the inserted row and the default status, and
     * `test/metabase/bookmarks/api_test.clj:19,23,34,173,212` each assert `:post 200`. A `@Created`
     * response would be more RESTful and would fail the parity gate.
     *
     * ## Validation happens first, and it happens here
     *
     * The retained handler body never runs for a bad `{model}` or `{id}`: the Malli argument schema
     * at `:50-52` rejects them beforehand. So [validatedTargetOf] runs before anything else, and no
     * permission check, no duplicate probe and no database access can precede it (AAP §0.9.1.1).
     * What reaches it through the module's own dispatch is narrower than the schema, for the same
     * reason it is narrower on the retained side -- see [validatedTargetOf], "What reaches this
     * method".
     *
     * ## The response is the RAW inserted row
     *
     * `(first (t2/insert-returning-instances! …))` returns the row it wrote (`:58`), and two frozen
     * consumers read it that way: the retained assertions take the physical item-id column off the
     * response (`api_test.clj:19,23,34,173,212`), and the frontend takes `bookmark.id` off it to
     * build a cache tag (`frontend/src/metabase/api/bookmark.ts:30-35`). The return type is
     * therefore [BookmarkRowDto] and emphatically not [BookmarkResultDto]: a different shape,
     * belonging to a different endpoint, sharing no key with this one but `id` -- which is what
     * makes the wrong choice fail loudly in one consumer and silently in the other.
     *
     * The 404, 403 and both 400 outcomes are raised by the service and rendered by
     * [BookmarkExceptionHandler]. They are deliberately not caught here.
     *
     * @param model the bookmark type, exactly as it arrived on the wire.
     * @param id the target item's id, exactly as it arrived on the wire.
     * @return the persisted row: its own `id` and `created_at`, the user id, and the one item-id
     *   column that applies.
     * @throws BookmarkRequestInvalidException 400 -- see [validatedTargetOf].
     */
    @PostMapping(BOOKMARK_ITEM_PATH)
    public fun createBookmark(
        @PathVariable(BOOKMARK_MODEL_VARIABLE) model: String,
        @PathVariable(BOOKMARK_ID_VARIABLE) id: String,
    ): BookmarkRowDto {
        val validated: ValidatedTarget = validatedTargetOf(model, id)
        return bookmarkService.createBookmark(validated.target, validated.itemId)
    }

    /**
     * `DELETE /api/bookmark/{model}/{id}` -- remove the calling user's bookmark, at **204**.
     *
     * Ports `src/metabase/bookmarks/api.clj:64-74`: one delete predicated on the caller's `user_id`
     * and the item-id column, then `api/generic-204-no-content` = `{:status 204, :body nil}`
     * (`src/metabase/api/common.clj:310-312`).
     *
     * ## There is deliberately NO permission check -- do not add one
     *
     * Not read, not write, and this is a decision rather than an omission. The request's
     * MUST-preserve wording asks for enforcement on create, read and delete; the retained code
     * enforces on create only, and AAP §0.9.3 C-7 resolves that conflict as **fidelity wins**,
     * because adding a check would change observable behaviour and break the parity gates. The
     * delete is scoped by `user_id`, so a caller can only ever remove their own bookmark. Adding
     * enforcement is a follow-on change with its own approval, outside this pilot.
     *
     * ## 204 whether or not a row matched
     *
     * The retained code never inspects the delete's return value (`:71-74`), and
     * `api_test.clj:41-50` deletes and re-deletes freely. A 404-on-zero-rows branch would change the
     * contract for a caller deleting an absent bookmark, so the service's `Unit` return is simply
     * not consulted.
     *
     * Validation still precedes the delete, for the same reason as on the create path: the retained
     * schema at `:66-68` is identical to the create path's.
     *
     * @param model the bookmark type, exactly as it arrived on the wire.
     * @param id the bookmarked item's id, exactly as it arrived on the wire.
     * @return the shared empty 204 -- see [BookmarkResponses.noContent].
     * @throws BookmarkRequestInvalidException 400 -- see [validatedTargetOf].
     */
    @DeleteMapping(BOOKMARK_ITEM_PATH)
    public fun deleteBookmark(
        @PathVariable(BOOKMARK_MODEL_VARIABLE) model: String,
        @PathVariable(BOOKMARK_ID_VARIABLE) id: String,
    ): ResponseEntity<Void> {
        val validated: ValidatedTarget = validatedTargetOf(model, id)
        bookmarkService.deleteBookmark(validated.target, validated.itemId)
        return BookmarkResponses.noContent()
    }

    /**
     * `PUT /api/bookmark/ordering` -- replace the calling user's bookmark ordering, at **204**.
     *
     * Ports `src/metabase/bookmarks/api.clj:80-87`, whose body is `save-ordering!` followed by
     * `api/generic-204-no-content`.
     *
     * ## Position is the payload
     *
     * The zero-based `ordering` column is the element's position in the received list, assigned by
     * `map-indexed` (`src/metabase/bookmarks/models/bookmark.clj:180-187`). The caller's list is
     * therefore passed through verbatim -- not sorted, not de-duplicated, not reordered -- so that a
     * duplicated pair still reaches the database and is still rejected by
     * `unique_bookmark_user_id_type_item_id`, exactly as today.
     * `test/metabase/bookmarks/api_test.clj:149-165` submits one order, asserts the subsequent
     * `GET /api/bookmark` reflects it, then submits a different order and asserts the new one; the
     * document and exploration legs repeat that at `:189-193` and `:228-232`. No accidental sort
     * survives those.
     *
     * ## Why the body is `@Valid`, and why nothing is caught
     *
     * `orderings` is required on the wire and [ReorderRequest] declares it nullable with
     * `@field:NotNull`, so an absent or explicitly null value fails BEAN validation and raises
     * `MethodArgumentNotValidException` -- one uniform translation path in the advice -- rather than
     * a Jackson binding error. An element-level type mismatch and a wholly missing body still arrive
     * as `HttpMessageNotReadableException`; the advice handles both. Declaring the parameter
     * correctly and letting the exception propagate is this method's entire part in that.
     *
     * `consumes` is deliberately not declared: it would answer 415 for a request the retained leg
     * accepts, since the retained stack parses the body in middleware without consulting a media
     * type on the route.
     *
     * [ReorderRequest.validatedOrderings] is read rather than `orderings`, so the non-null list the
     * service requires is obtained without `!!`. It is safe here precisely because validation has
     * already passed by the time the handler is entered.
     *
     * An empty list is valid input and is not short-circuited: `[:sequential …]` accepts it
     * (`:84-85`) and the retained implementation deletes every ordering row and inserts none, which
     * is the documented way to clear an ordering. Skipping the call would leave the previous
     * ordering in place -- a different observable result.
     *
     * @param request the submitted total ordering.
     * @return the shared empty 204 -- see [BookmarkResponses.noContent].
     */
    @PutMapping(BOOKMARK_ORDERING_PATH)
    public fun reorderBookmarks(
        @Valid @RequestBody request: ReorderRequest,
    ): ResponseEntity<Void> {
        bookmarkService.saveOrdering(request.validatedOrderings)
        return BookmarkResponses.noContent()
    }

    // =================================================================================
    // Route-parameter validation -- the port of the Malli argument schema
    // =================================================================================

    /**
     * Validates the `{model}` and `{id}` segments together and resolves them, or refuses the request
     * with **400** naming EVERY failure.
     *
     * Ports the argument schema `[:map [:model Models] [:id ms/PositiveInt]]` shared by the create
     * and delete routes (`src/metabase/bookmarks/api.clj:50-52`, `:66-68`).
     *
     * ## What reaches this method -- and why the parts that do not are still ported here
     *
     * `api.macros/defendpoint` infers a Clout route regex from that same schema
     * (`src/metabase/api/macros.clj:179-205` via `src/metabase/api/common/internal.clj:34-64`), so on
     * the retained side a `{model}` outside the five kinds, or an `{id}` that is not `[1-9]\d*`,
     * matches **no route**: the namespace handler answers `(respond nil)`
     * (`src/metabase/api/macros.clj:773-775`) and the host's terminal 404 answers. The Malli refusal
     * at `:50-52` is real and **unreachable through the router**.
     * `metabase.bookmarks.BookmarksModule` reproduces that ownership test exactly, so those requests
     * are declined before the `DispatcherServlet` and never arrive here either. This method therefore
     * mirrors a retained schema that is equally unreachable from the wire -- which is the faithful
     * shape, not dead code, and is why it must not be deleted as unused. Nor may the module's
     * patterns be loosened to "reach" it: that was the measured divergence
     * `backend/bookmarks/PARITY.md` §10.8 closed, where `DELETE /api/bookmark/card/007` answered 204
     * against the retained 404.
     *
     * Two live paths remain, and both are exercised:
     *
     *  - **An `{id}` that satisfies the route pattern but no `Long`.** `[1-9]\d*` admits
     *    `99999999999999999999`, so both stacks route it and both refuse it in the handler layer:
     *    the retained decoder leaves a value it cannot parse for `[:int {:min 1}]` to reject, and
     *    [positiveItemIdOf] does the same. Measured on both legs, the 400 bodies are identical
     *    (`BookmarkDifferentialResponseTest`, `PARITY.md` §9). This is the case that makes the
     *    method live production code.
     *  - **A direct dispatch into the `DispatcherServlet`**, which is what `BookmarkControllerTest`
     *    does to assert the whole envelope -- including the `{model}` failure and the aggregation of
     *    both failures into one body, neither of which the module's dispatch can produce.
     *
     * ## Why the segments are bound as raw strings and checked by hand
     *
     * Two independent reasons, both decisive.
     *
     *  1. **[TargetKind]'s members are upper-cased** (`CARD`, `DASHBOARD`, …) while the wire values
     *     are lowercase (`card`, `dashboard`, …), and Spring's default `String`-to-enum converter is
     *     `Enum.valueOf`, which would not map `"card"` to `CARD`. The bijection lives in
     *     [BookmarkTargets] -- one source of truth, shared with the ordering DTO's vocabulary and
     *     with the OpenAPI descriptors -- and is consulted rather than restated, because a second
     *     copy is how a sixth bookmark type gets half-added later.
     *  2. **A converter failure cannot reproduce the retained body.** It raises
     *     `MethodArgumentTypeMismatchException`, whose shape is nothing like Malli's, and Spring
     *     resolves arguments one at a time, so it reports only the FIRST failing one. The retained
     *     pipeline decodes the whole route-parameter map and then validates it in a single pass,
     *     building both output projections from one explanation
     *     (`src/metabase/api/macros.clj:400-426`), so a request with a bad `{model}` AND a bad
     *     `{id}` receives ONE response naming both.
     *
     * ## Nothing short-circuits
     *
     * Both segments are examined before either is reported, and both failures are handed to
     * [BookmarkValidationErrors.exceptionFor] in one call so the two projections carry both entries.
     * Returning after the first failure would be the natural shape and would produce a body the
     * retained leg never emits.
     *
     * ## The `{id}` contract, and the captured consequences
     *
     * `ms/PositiveInt` is `[:int {:min 1, …}]` (`src/metabase/util/malli/schema.clj:138-146`),
     * applied AFTER the retained decoder has tried to turn the segment into an integer. That decoder
     * leaves a value it cannot parse untouched, and its parse is `Long/parseLong`, which
     * `String.toLongOrNull` matches exactly -- same accepted sign characters, same rejection of
     * surrounding whitespace, same rejection of overflow. So:
     *
     * | Segment                  | Outcome                                              |
     * |--------------------------|------------------------------------------------------|
     * | `42`                     | accepted as `42`                                     |
     * | beyond `Long` range      | 400; the quoted string, having overflowed            |
     * | `0`, `-1`                | 400; reported as the NUMBER                          |
     * | `abc`, `1.5`, `1e3`      | 400; reported as the quoted STRING                   |
     * | `007`                    | `parseLong` would read `7` -- see below              |
     *
     * The last three rows are reachable only by a **direct dispatch into the `DispatcherServlet`**,
     * which is what `BookmarkControllerTest` does: through the module's own dispatch all five of those
     * segments are declined before this method, because `[1-9]\d*` refuses them and so does the
     * retained route. `007` is the one worth naming, since `parseLong` would silently accept it as
     * `7`: the ownership test is what stops it, and removing that pattern would resurrect the
     * divergence `backend/bookmarks/PARITY.md` §10.8 closed.
     *
     * `Long` and not `Int`, matching `BookmarkService.createBookmark`: Malli's `:int` admits a value
     * beyond 32-bit range, so narrowing here would either wrap -- silently addressing a DIFFERENT
     * row -- or invent a 400 the retained leg does not produce. The service layer decides what an
     * id too wide for the column means on each path.
     *
     * The rendered value in the response body is not chosen here either:
     * [BookmarkValidationErrors.invalidIdFailure] applies the retained decoder's own rule, which is
     * why `"0"` is reported as a number while `"abc"` is reported as a string.
     *
     * Both segments are non-null by construction: a `PathPattern` capture requires at least one
     * character, so neither can be absent or empty for a request that matched. The failure factories
     * accept a null for the sake of a caller that has no such guarantee; this one always has a value
     * to report.
     *
     * @param rawModel the `{model}` segment, percent-decoded by the pattern match -- as the retained
     *   leg also decodes it, with `decode-route-params`, after matching.
     * @param rawId the `{id}` segment, likewise.
     * @return the resolved target and its positive item id.
     * @throws BookmarkRequestInvalidException 400 with the two-key validation body, naming the
     *   `{model}` failure, the `{id}` failure, or both.
     */
    private fun validatedTargetOf(rawModel: String, rawId: String): ValidatedTarget {
        val target: TargetKind? = BookmarkTargets.targetKindFor(rawModel)
        val itemId: Long? = positiveItemIdOf(rawId)

        if (target != null && itemId != null) {
            return ValidatedTarget(target, itemId)
        }

        // Both are collected before either is thrown, in the schema's declaration order. At most two
        // can fail, because the route schema declares exactly two members.
        val failures: List<BookmarkValidationFailure> = buildList {
            if (target == null) {
                add(BookmarkValidationErrors.invalidModelFailure(rawModel))
            }
            if (itemId == null) {
                add(BookmarkValidationErrors.invalidIdFailure(rawId))
            }
        }
        throw BookmarkValidationErrors.exceptionFor(failures)
    }

    /**
     * [raw] as a positive item id, or `null` when it is not one.
     *
     * The decode-then-validate order of the retained pipeline, in one expression: parse as an
     * integer exactly as `Long/parseLong` does, then apply the schema's `:min 1`. Both steps have to
     * fail the same way -- an unparseable segment and a parseable non-positive one are both 400s,
     * differing only in how the rejected value is rendered, which
     * [BookmarkValidationErrors.invalidIdFailure] handles.
     */
    private fun positiveItemIdOf(raw: String): Long? =
        raw.toLongOrNull()?.takeIf { candidate -> candidate >= MINIMUM_ITEM_ID }

    /**
     * A `{model}`/`{id}` pair that has passed the schema.
     *
     * A named pair rather than a `Pair` so the two values cannot be swapped at a call site, and
     * private because it is an internal step of this file's validation rather than part of any
     * contract. Immutable, and never held beyond the handler invocation that built it.
     *
     * @property target the resolved bookmark target -- the ITEM model, never the bookmark model.
     * @property itemId the item's id, guaranteed `>= 1`.
     */
    private class ValidatedTarget(
        val target: TargetKind,
        val itemId: Long,
    )
}
