/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/BoundaryFacade.kt
 *
 * THE interface named in the request's Interop Boundary clause: "All calls MUST go through a single
 * facade (`backend/clojure-compat`, matching the retained-code interop pattern)". It is one of the eight
 * frozen `metabase.compat` SPI types (AAP 0.2.4, 0.9.1.1) and the only one of the eight that declares
 * behaviour -- `TargetKind`, `AccessResult` and `ContentCheck` are its vocabulary, `HostRequest`,
 * `HostResponse`, `HostServices` and `ModuleHandler` are the dispatch SPI around it. Everything else in
 * this module -- `ClojureRuntime`, `RingTypes`, `AppDbDataSource`, `ModuleClassLoader`, `RingEntryPoint`,
 * `ScopeGuard`, `BoundaryFacadeImpl` -- is host infrastructure that a ported module may NOT call.
 *
 * Two constraints on this file are contractual rather than stylistic.
 *
 *   1. THE DECLARATION IS FROZEN. AAP 0.9.1.1 prints this signature and it is reproduced below character
 *      for character: four functions named `currentUserId`, `checkRead`, `checkWrite` and
 *      `checkAllowedContent`; parameter names `target`, `id` and `collectionId`; parameter types
 *      `TargetKind` and `Long`; return types `Int?`, `AccessResult`, `AccessResult` and `ContentCheck`.
 *      `Int?` for the user id and `Long` for entity ids are the AAP's choices and are deliberately not
 *      "tidied" into one width. `:verifySeamBytecode` in `backend/build.gradle.kts` reads the constant
 *      pool of every class `:bookmarks` compiles and fails that build on any `metabase.compat.*` name
 *      outside the eight, and `:bookmarks` injects this interface -- so a rename, a moved package, a
 *      re-typed parameter or an added member breaks a DIFFERENT module's build, which is a confusing
 *      failure to debug. Nothing here is a matter of taste.
 *
 *   2. NO CLOJURE TYPE MAY BE NAMED HERE. AAP 0.4.1 confines Clojure types to five files inside this
 *      module -- ClojureRuntime.kt, RingTypes.kt, BoundaryFacadeImpl.kt, RingEntryPoint.kt and
 *      ScopeGuard.kt -- and this is not one of them. Hence: no import of any kind (the three vocabulary
 *      types are same-package), no qualified `clojure.*` reference, no reflective string literal, and no
 *      `Throwable` in any signature. The retained side signals refusal by throwing; that throw is caught
 *      and translated INSIDE compat, and what crosses the seam is `ContentCheck` or an `AccessResult`.
 *      No servlet, Spring, Exposed or Jackson type appears either -- those exist only inside the
 *      child-first classloader `:bookmarks` is shaded into (AAP 0.4.4). Clojure var and function NAMES do
 *      appear below, in prose, as citations of the retained behaviour each operation delegates to.
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that -- so no
 * rule governs this file, and its absence is not licence to lower the bar. What binds instead is the AAP:
 * 0.9.2's verbatim Interop Boundary clause (quoted in the documentation below), 0.2.4's one-seam and
 * "delegate decisions, never replicate them" rules, and the zero-discrepancy fidelity gate of 0.10.2.
 */

package metabase.compat

/**
 * The single facade through which a ported Kotlin module reaches retained Clojure.
 *
 * Three capabilities, four methods. This interface is the *entire* permitted vocabulary for a ported
 * module's dealings with the retained backend: identity, authorization, and collection content
 * validation. Anything a module cannot express through these four calls, it must not need.
 *
 * ## The clause this type implements
 *
 * Reproduced from AAP 0.9.2, which reproduces it verbatim from the request:
 *
 * > The Kotlin `bookmarks` module MUST NOT call those modules directly. All calls MUST go through a single
 * > facade (`backend/clojure-compat`, matching the retained-code interop pattern), exposing exactly:
 * > current-user lookup (equivalent to `*current-user-id*` resolution); collection permission check
 * > (`can-read?` / `can-write?` on a collection id). Facade behavior MUST be verified identical to native
 * > Clojure calls for the same inputs (allow/deny parity) before the pilot is considered complete.
 *
 * "Those modules" are the owners of F-019 and F-020 -- `metabase.permissions`, `metabase.session`,
 * `metabase.users`, `metabase.sso`, `metabase.api-keys`, `metabase.oauth-server` and the session
 * middleware -- plus the `app-db` core, all of which AAP 0.3.2 places out of scope and reachable only
 * from here. Two departures from the clause's wording are recorded decisions rather than drift, and each
 * is explained on the member it affects: `checkRead`/`checkWrite` are parameterized by
 * `(target, id)` rather than by a collection id (AAP 0.9.3 C-5), and a third operation --
 * [checkAllowedContent] -- is offered despite the clause's "exactly" (AAP 0.9.3 C-8).
 *
 * ## Delegate decisions, never replicate them
 *
 * Every method hands a *whole* question to Clojure and returns its answer. None of them is a Kotlin
 * restatement of a retained rule, and none may become one (AAP 0.2.4). `metabase.models.interface/can-read?`
 * for a Card alone routes through parent-collection inheritance, collection-id-only read models,
 * dashboard-internal cards, tenant scoping and sandboxing (`src/metabase/permissions/core.clj:88-100`); a
 * Kotlin reimplementation of any part of that would not be a refactor but a permission bug with a slow
 * fuse. The corollary is that this interface is deliberately thin: it offers no predicate helpers, no
 * caching, no batching and no "does this collection exist" convenience, because each would be a decision
 * taken on this side of the seam.
 *
 * ## Ordering in the create path
 *
 * `POST /api/bookmark/{model}/{id}` must call these operations in the order the retained handler issues
 * its statements (`src/metabase/bookmarks/api.clj:53-58`), because each step's failure mode is a different
 * status code and the order between them is observable:
 *
 *  1. resolve the target from the validated `{model}` path segment to a [TargetKind];
 *  2. [checkRead] on that target and id -- [AccessResult.NotFound] answers **404**,
 *     [AccessResult.Denied] answers **403** (`api/read-check` at `src/metabase/api/common.clj:333-353`);
 *  3. the module's own duplicate check -- an existing bookmark for this caller answers **400** with
 *     `"Bookmark already exists"` (`src/metabase/bookmarks/api.clj:55-57`);
 *  4. for [TargetKind.COLLECTION] **only**, [checkAllowedContent] -- [ContentCheck.Rejected] answers
 *     **400** with its message verbatim;
 *  5. insert, then read the persisted row back and return it.
 *
 * No permission check precedes validation of `model` and `id`: Malli rejects a bad model or a
 * non-positive id before the handler body runs at all (`src/metabase/bookmarks/api.clj:50-52`), so a
 * malformed request must answer 400 without ever reaching this facade. Steps 3 and 5 are the module's own
 * Exposed queries and are named here only to fix the position of steps 2 and 4 between them.
 *
 * ## Thread affinity -- the one contract a caller can break without a compile error
 *
 * **Every method must be called synchronously, on the request thread.** No executor, async servlet,
 * `CompletableFuture` or thread pool may sit between the Ring handler and the caller (AAP 0.7.3, 0.2.4).
 *
 * The reason is that the state these operations read is thread-local. `*current-user-id*` is a `^:dynamic`
 * Var (`src/metabase/api/common.clj:104-106`) bound per request by `wrap-current-user-info` and
 * `bind-current-user` (`src/metabase/server/middleware/session.clj:366-375,385-400`), and the permission
 * multimethods resolve the acting principal from that same set of bindings rather than from any argument.
 * Hand the work to another thread and the bindings do not follow: the facade sees the unbound defaults,
 * `currentUserId()` returns `null` and every check answers as it would for an anonymous caller. Nothing
 * fails to compile, nothing throws, and the request quietly gets the wrong answer -- which is why this
 * belongs in the contract rather than in a design note.
 *
 * Executing on the already-bound thread is also what makes the fidelity gate reachable at all: it is the
 * only arrangement in which the facade and a native Clojure call see the same principal *by construction*.
 * Reconstructing a principal from a user id is provably lossy -- see [currentUserId].
 *
 * ## How an implementation reaches a module
 *
 * A module never constructs one. `RingEntryPoint` builds the compat-internal implementation, packs it
 * into `HostServices` alongside the application-database `DataSource`, and passes that to
 * `ModuleHandler.init` once, before the first request; the module exposes its members as beans and takes
 * them by **constructor injection** throughout, which is what lets the parity tests substitute a
 * recording implementation for the real one (AAP 0.4.5, 0.9.1.1).
 *
 * ## What is deliberately absent
 *
 *  * **Database access.** The `DataSource` arrives as a *value* in `HostServices` at `init`, not as a call
 *    a controller can make (AAP 0.9.1.1). Adding a query method here would let a module reach the app-db
 *    core through the facade, which AAP 0.3.2 forbids.
 *  * **The OAuth scope check.** `defendpoint` applies `ensure-scopes-checked` automatically to endpoints
 *    that declare no `:scope` (`src/metabase/api/macros.clj:654,661`), and `ScopeGuard` re-applies it at
 *    the request layer, per matched operation. It is not a facade concern: AAP 0.7.3 is explicit that
 *    "conflating the two would test the wrong layer".
 *  * **HTTP.** No status code, header, body or error shape appears in this interface. The results are
 *    three-valued and two-valued *decisions*; mapping them onto the wire is `BookmarkExceptionHandler`'s
 *    job in `backend/bookmarks`.
 *  * **Default implementations.** No member has a body. An interface default here would let a module get a
 *    silently wrong answer if a future implementation failed to override it -- on a permission path, the
 *    worst possible place for a silent default.
 *
 * ## Verification
 *
 * Fidelity is measured with zero tolerance, not asserted. `BoundaryFacadeParityTest` runs the 342-case
 * matrix of AAP 0.9.1.1 against native Clojure calls -- 300 permission cases (five targets x five
 * principals x six states x two arities), 30 API-key read cases and 12 content-validation cases -- plus
 * the two [currentUserId] assertions, on and off the bound thread. Zero discrepancies (AAP 0.9.2, 0.10.2).
 *
 * @see TargetKind for the five authorization targets a permission check may name.
 * @see AccessResult for why a permission answer is three-valued rather than a `Boolean`.
 * @see ContentCheck for the two-valued content-validation answer and its message contract.
 */
interface BoundaryFacade {

    /**
     * Operation 1 -- current-user lookup, equivalent to `*current-user-id*` resolution.
     *
     * Reads the binding on the calling thread; `null` for an unauthenticated caller.
     *
     * The retained Var is
     * `(def ^:dynamic ^Integer *current-user-id* "Int ID or `nil` of user associated with current API
     * call." nil)` at `src/metabase/api/common.clj:104-106`. The return type is `Int?` because that is
     * exactly what the Var holds: a boxed `^Integer` that may be `nil`. `metabase.models.interface`
     * consumes it the same way -- its `current-user-id` is a plain deref of that Var
     * (`src/metabase/models/interface.clj:727-730`) -- so this operation is a deref and nothing more.
     *
     * ### The implementation must never rebind, in production
     *
     * The request thread already carries the binding, established by `wrap-current-user-info` and
     * `bind-current-user` (`src/metabase/server/middleware/session.clj:366-375,385-400`) before the router
     * dispatches. Reading it is therefore correct and rebinding it would be actively wrong, because
     * reconstruction from a user id is **provably lossy**:
     *
     *  * `with-current-user-fetch-user-for-id` (`src/metabase/request/session.clj:61-71`) selects five
     *    aliased columns from `:model/User` -- `[:id :metabase-user-id]`, `[:is_superuser :is-superuser?]`,
     *    `[:is_data_analyst :is-data-analyst?]`, `[:locale :user-locale]` and `:settings`;
     *  * `do-with-current-user` (`src/metabase/request/session.clj:36-59`) binds strictly more than that:
     *    `*is-group-manager?*` from `:is-group-manager?`, and `*current-user-permissions-set*` from a
     *    supplied `:permissions-set` -- falling back to recomputing it from the user id when none was
     *    supplied. Neither key is among the five columns fetched above.
     *
     * So a rebuilt principal drops group-manager state and substitutes a recomputed permissions set for
     * the request's own. That is not a rounding error on a permission path, and it is why AAP 0.7.3 forbids
     * an executor between the Ring handler and this call rather than merely discouraging one.
     *
     * The only sanctioned use of `do-with-current-user` anywhere in this pilot is test-only: the parity
     * harness needs it to construct the `nil`-principal case, which by definition has no session to
     * compose (AAP 0.5.2's test-only allow-list, AAP 0.7.3).
     *
     * @return the acting principal's user id, or `null` when the caller is unauthenticated -- which is
     *   also what an implementation reads if it is invoked off the request thread, so a `null` here is a
     *   contract violation as often as it is an anonymous caller.
     */
    fun currentUserId(): Int?

    /**
     * Operation 2, read arity -- may the acting principal *read* this target?
     *
     * Existence from `toucan2.core/select-one` on the target model; permission from
     * `metabase.models.interface/can-read?` under the caller's existing bindings.
     *
     * ### Two steps, in this order, because both are observable
     *
     * This reproduces `api/read-check` (`src/metabase/api/common.clj:333-353`), whose one-argument arity
     * runs `check-404` and only then `check-403` on `(mi/can-read? obj)`, and whose two-argument arity is
     * literally `(read-check (t2/select-one entity :id id))` (`:349-350`) -- the form the retained create
     * path calls with the resolved item model (`src/metabase/bookmarks/api.clj:53-54`). So:
     *
     *  1. select the row for [target] and [id]; nothing came back -> [AccessResult.NotFound] -> **404**;
     *  2. dispatch `can-read?` on the **instance** just selected; falsey -> [AccessResult.Denied] ->
     *     **403**; truthy -> [AccessResult.Allowed].
     *
     * Dispatching on the instance is not optional. `can-read?` publishes
     * `{:arglists '([instance] [model pk])}` (`src/metabase/models/interface.clj:620-630`), and the
     * `[model pk]` arity looks like a one-call answer but collapses "absent" and "denied" into a single
     * `false` -- destroying exactly the split [AccessResult] exists to carry. The facade therefore does
     * the select itself. `metabase.permissions.core` does **not** re-export these two multimethods
     * (verified: zero occurrences of `can-read?` or `can-write?` in `src/metabase/permissions/core.clj`),
     * which is why the retained namespace this delegates to is `metabase.models.interface`.
     *
     * ### Why `(target, id)` and not a collection id
     *
     * AAP 0.9.3 **C-5**. The request described the check as `can-read?`/`can-write?` "on a collection id",
     * but the retained handler read-checks the **item** model it resolves from the private `lookup` map
     * (`src/metabase/bookmarks/api.clj:53-54`), so a collection-id-only facade simply could not authorize
     * `POST /api/bookmark/card/:id`. Resolving item to collection on the Kotlin side was considered and
     * rejected for the reason in the interface documentation above: `mi/can-read?` for a Card routes
     * through parent-collection inheritance, collection-id-only read models, dashboard-internal cards,
     * tenant scoping and sandboxing (`src/metabase/permissions/core.clj:88-100`), so a Kotlin restatement
     * would drift into a permission bug. Parameterizing by target is what keeps the decision in Clojure.
     *
     * @param target which model to authorize against -- always the **item** model ([TargetKind.CARD] is
     *   `:model/Card`, never `:model/CardBookmark`); substituting the bookmark row would authorize the
     *   caller against their own bookmark instead of the thing it points at.
     * @param id primary key of the target row. Validated as positive by the caller before it gets here
     *   (`src/metabase/bookmarks/api.clj:50-52`), so an implementation treats an absent row as
     *   [AccessResult.NotFound] rather than as bad input.
     * @return the three-valued decision: [AccessResult.NotFound], [AccessResult.Denied] or
     *   [AccessResult.Allowed]. Never `null`, and never a `Boolean` in disguise.
     */
    fun checkRead(target: TargetKind, id: Long): AccessResult

    /**
     * Operation 2, write arity -- may the acting principal *write* this target?
     *
     * Existence from `toucan2.core/select-one` on the target model; permission from
     * `metabase.models.interface/can-write?` under the caller's existing bindings. Semantics, ordering and
     * return values are exactly those of [checkRead], with `can-write?`
     * (`src/metabase/models/interface.clj:632-642`, the same `{:arglists '([instance] [model pk])}` shape)
     * substituted for `can-read?`.
     *
     * ### On the interface, called by no endpoint -- and that is correct
     *
     * AAP 0.9.3 **C-7**. The request's Interop Boundary names `can-write?`, so it is here and it is
     * asserted across its half of the 300-case parity matrix. But **no current `/api/bookmark` code path
     * calls it**, and no new path may start calling it as part of this pilot:
     *
     *  * `GET /api/bookmark` is user-scoped SQL with no per-item check at all
     *    (`src/metabase/bookmarks/api.clj:37-42`);
     *  * `DELETE /api/bookmark/{model}/{id}` deletes by `(user_id, item_id)` with no permission call
     *    whatsoever, and returns 204 whether or not a row matched (`src/metabase/bookmarks/api.clj:64-74`);
     *  * `POST` uses the read arity, because `api/read-check` is what the retained handler calls (`:54`).
     *
     * This is a fidelity pilot: adding enforcement where the baseline has none would change observable
     * behaviour and fail the parity gates it exists to satisfy. So do not "fix" the apparent gap by wiring
     * this method into `DELETE`. Adding enforcement is a follow-on decision with its own approval, outside
     * this pilot (AAP 0.9.3 C-7).
     *
     * @param target which model to authorize against -- the item model, exactly as for [checkRead].
     * @param id primary key of the target row.
     * @return the same three-valued decision [checkRead] returns, so that a caller which one day does
     *   enforce writes gets the 404-before-403 ordering for free.
     */
    fun checkWrite(target: TargetKind, id: Long): AccessResult

    /**
     * Operation 3 -- collection content validation, per the C-8 default in AAP 0.9.3.
     *
     * Wraps `metabase.collections.models.collection/check-allowed-content` for the
     * `:model/CollectionBookmark` content type.
     *
     * ### Why a third operation exists at all
     *
     * The request said "exposing exactly" two capabilities, and this is a third. AAP 0.9.3 **C-8** records
     * the decision and the default the plan applies: expose it. The alternative -- omitting it -- would
     * silently drop an enterprise validation the current code enforces, which no reading of the fidelity
     * gates supports. It cannot be folded into [checkRead] either: a refusal here is an HTTP **400
     * carrying a human-readable message**, and collapsing it into a permission result would turn that into
     * a 403 with no message, breaking the frozen `/api/bookmark` contract instead of simplifying it.
     *
     * ### Why the parameter is a collection id alone
     *
     * `check-allowed-content` takes a content type *and* a collection id, but the bookmarks call site
     * supplies a fixed keyword for the first: `src/metabase/bookmarks/models/bookmark.clj:189-195` passes
     * `:model/CollectionBookmark` on both hooks, `t2/define-before-insert` and `t2/define-before-update`.
     * Because it never varies, the implementation supplies it internally and it does not appear on the
     * boundary (AAP 0.7.5) -- a parameter no caller can vary is a parameter two implementations can
     * disagree about. It also keeps a Clojure keyword off this side of the seam.
     *
     * ### The translation contract
     *
     * The OSS implementation is a no-op returning `true`
     * (`src/metabase/collections/models/collection.clj:487-491`), and because the enterprise definition
     * declares `:feature :library`, `defenterprise` falls back to that no-op when the feature is off;
     * both legs yield [ContentCheck.Ok]. The enterprise implementation
     * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:23-36`) reads the target
     * collection's `:type` and throws `(ex-info error-message {:status-code 400})` when the content type is
     * not permitted there.
     *
     * That throw shape is the one detail that must not be approximated: **the human-readable text is the
     * exception message and `ex-data` carries only `:status-code`**, so an implementation reads the message
     * from `ex-message` and never from `ex-data` -- there is no message key there to find, and a facade
     * that looks for one yields a 400 with an empty body. The message is propagated verbatim, not matched
     * against a known set, so a wording change on the retained side needs no change on this side.
     *
     * ### Why the module calls this explicitly
     *
     * Toucan applies the check through a `before-insert` hook, so the retained handler never calls it by
     * name. Exposed has no lifecycle hook, so the ported module invokes it explicitly -- for
     * [TargetKind.COLLECTION] targets only, after the duplicate check and before the insert (AAP 0.4.3,
     * 0.7.5, and step 4 of the create path above).
     *
     * @param collectionId the collection the bookmark would be created against -- the value the retained
     *   hook reads from the bookmark's `:collection_id`.
     * @return [ContentCheck.Ok] to proceed, or [ContentCheck.Rejected] whose `message` the caller returns
     *   verbatim as the body of a **400**.
     */
    fun checkAllowedContent(collectionId: Long): ContentCheck
}
