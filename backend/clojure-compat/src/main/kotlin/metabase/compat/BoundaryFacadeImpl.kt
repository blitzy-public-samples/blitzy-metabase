/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/BoundaryFacadeImpl.kt
 *
 * The compat-internal implementation of `BoundaryFacade`, and the file the pilot's headline gate is
 * written against. AAP 0.9.2, quoting the request verbatim: "Facade behavior MUST be verified
 * identical to native Clojure calls for the same inputs (allow/deny parity) before the pilot is
 * considered complete." AAP 0.10.2 fixes the measurement at 342 cases with zero discrepancies and no
 * tolerance. Every decision in this file is therefore a fidelity decision, and each one is recorded
 * on the member it affects rather than left to be inferred.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------------------
 * Four operations, each of which hands a WHOLE question to retained Clojure and returns its answer:
 *
 *   currentUserId()                    reads the per-request identity binding
 *   checkRead(target, id)              existence, then read permission
 *   checkWrite(target, id)             existence, then write permission
 *   checkAllowedContent(collectionId)  the enterprise collection content-validation check
 *
 * There is no fifth operation, no helper, no cache and no fast path. AAP 0.2.4: "Delegate decisions,
 * never replicate them." The retained read predicate for a Card alone routes through
 * parent-collection inheritance, collection-id-only read models, dashboard-internal cards, tenant
 * scoping and sandboxing (src/metabase/permissions/core.clj:88-100); a Kotlin restatement of any part
 * of that would not be a refactor but a permission bug with a slow fuse. So this file resolves vars,
 * invokes them on the caller's thread, and translates what comes back into the three SPI vocabulary
 * types. It decides nothing itself.
 *
 * THE SEAM, AND THIS FILE'S PLACE IN IT (AAP 0.2.4, 0.4.1)
 * -------------------------------------------------------------------------------------------------
 * This is one of exactly five sources in the `backend/` tree permitted to NAME a Clojure type -- with
 * ClojureRuntime.kt, RingTypes.kt, RingEntryPoint.kt and ScopeGuard.kt. That permission is what makes
 * the seam rule true everywhere else: the retained side signals refusal by throwing a
 * `clojure.lang.ExceptionInfo`, and this file catches it and returns a `ContentCheck`, so the ported
 * module never holds a Clojure value and never names a Clojure type.
 *
 * The permission is narrow in the other direction too. Nothing here may name a Spring, Jakarta
 * servlet, Exposed or Jackson type -- none is on this module's compile classpath at all
 * (backend/clojure-compat/build.gradle.kts declares Clojure `compileOnly` plus kotlin-stdlib, and
 * nothing else) -- and nothing here may name a `metabase.bookmarks` type, because the dependency
 * direction is one way: the module depends on compat, compat knows nothing of the module.
 *
 * There is no logging in this file, and its absence is deliberate rather than an omission. This
 * module declares no logging dependency (the ported module's logs reach the host's Log4j 2 through
 * SLF4J from inside the child-first classloader; compat has no such binding), and neither
 * `metabase.util.log` nor `metabase.events` is on AAP 0.5.2's production allow-list. The one place
 * that costs something observable is recorded on `checkRead` below, where it is a documented
 * divergence rather than a silent one.
 *
 * THE SANCTIONED CLOJURE SURFACE, EXHAUSTIVELY (AAP 0.5.2)
 * -------------------------------------------------------------------------------------------------
 * Written namespace-then-var-then-operation rather than in Clojure's qualified form, because an
 * earmuffed var name written directly after a qualifying slash would open a nested block comment and
 * Kotlin's block comments nest:
 *
 *   metabase.api.common                     *current-user-id*      deref, per call
 *   metabase.models.interface                can-read?             invoke, 1-arity
 *   metabase.models.interface                can-write?            invoke, 1-arity
 *   toucan2.core                             select-one            invoke, 3-arity
 *   metabase.collections.models.collection   check-allowed-content invoke, 2-arity
 *
 * Five vars, four namespaces, and every one of them is on AAP 0.5.2's production allow-list. Two
 * functions on that section's TEST-ONLY list are named nowhere in this file and must stay that way:
 * `do-with-current-user` and `with-current-user-fetch-user-for-id`, both in `metabase.request.session`.
 * The reason is on `currentUserId` below -- they reconstruct a principal, and reconstruction is
 * provably lossy.
 *
 * Namespace loading is not done here: ClojureRuntime.fn and ClojureRuntime.deref require the
 * namespace on first use, and RingEntryPoint additionally warms these namespaces during its own lazy
 * initialization, before it installs the module classloader as the thread context loader.
 */

package metabase.compat

import clojure.lang.ExceptionInfo
import clojure.lang.IFn

/**
 * The production [BoundaryFacade]: a thin, stateless translator over five retained Clojure vars.
 *
 * ## How an instance reaches a ported module
 *
 * `RingEntryPoint` constructs one, packs it into `HostServices` alongside the application-database
 * `DataSource`, and passes that to `ModuleHandler.init` once, before the first request. The module
 * exposes the facade as a bean and takes it by **constructor injection** throughout (AAP 0.4.5),
 * which is what lets a test substitute a recording [BoundaryFacade] for this class. A module never
 * constructs this type and, because it is not one of the eight SPI types, could not name it: the root
 * build's bytecode reference check fails a ported module's build on any other `metabase.compat` name.
 *
 * ## Why the constructor takes nothing
 *
 * AAP 0.4.5 asks for constructor dependency injection, and the collaborator this class would inject
 * is `ClojureRuntime` -- which is a Kotlin `object`, i.e. a process-wide singleton whose class
 * initializer is documented and tested to touch no Clojure at all. There is nothing per-instance to
 * hand it, so the class depends on that object directly and stays trivially constructible. The
 * injection AAP 0.4.5 is really about happens one level up, at the interface: the module injects
 * `BoundaryFacade`, not this implementation. Adding a constructor seam here would buy nothing a test
 * can use either -- the parity matrix compares this class against native Clojure calls, so it needs
 * the real runtime, not a substitute for it.
 *
 * ## Construction touches nothing
 *
 * No var is resolved, no namespace is loaded and no keyword is interned until the operation that
 * needs it is first called. Every handle below is a `Lazy`, and that is a correctness requirement
 * rather than a performance one: `src/metabase/api_routes/routes.clj:182` names `RingEntryPoint` on
 * **both** arms of the `-Dmb.bookmarks.impl=clojure` rollback switch, so this class can be
 * constructed during the release AOT sweep, during `bun run generate-openapi`, and inside
 * `./bin/mage` -- build steps that have no database. Loading `metabase.app-db.connection` eagerly
 * would open a c3p0 connection pool in one of them (`src/metabase/app_db/connection.clj:91-94`), and
 * a throwing initializer would break the very rollback path that exists to recover from a failure of
 * this port.
 *
 * ## Handles are memoized; values never are
 *
 * A var handle is stable for the life of the process, so each is resolved once. A var's *value* is
 * not, and nothing here caches one. `*current-user-id*` in `metabase.api.common` is read afresh on
 * every call, and no permission answer is memoized per user or per id: permissions are per-request
 * state, and caching one request's answer would be an authorization bug wearing the costume of a
 * performance optimization. There is likewise no database access of this class's own -- the only
 * `SELECT` it causes is the one `toucan2.core/select-one` issues on its behalf, which is exactly the
 * statement the retained code issues (AAP 0.2.2 keeps that statement on Toucan by design).
 *
 * ## Thread affinity: the contract a caller can break without a compile error
 *
 * Every method must be called synchronously, on the request thread. No executor, async servlet,
 * `CompletableFuture` or thread pool may sit between the Ring handler and these calls
 * (AAP 0.7.3, 0.2.4).
 *
 * The state read here is thread-local. `*current-user-id*` is a `^:dynamic` var
 * (`src/metabase/api/common.clj:104-106`) bound per request by `wrap-current-user-info` and
 * `bind-current-user` (`src/metabase/server/middleware/session.clj:366-375,385-400`) before the
 * router dispatches, and the permission multimethods resolve the acting principal from that same set
 * of bindings rather than from any argument. Hand the work to another thread and the bindings do not
 * follow: the facade sees unbound defaults, [currentUserId] answers `null`, and every check answers
 * as it would for an anonymous caller. Nothing fails to compile and nothing throws -- the request
 * quietly gets the wrong answer. Executing on the already-bound thread is also what makes the
 * fidelity gate reachable at all (AAP 0.2.3): it is the only arrangement in which this facade and a
 * native Clojure call see the same principal *by construction*.
 *
 * ## Exceptions from the delegated call propagate untouched
 *
 * Only one delegated call has a translated failure mode, and it is [checkAllowedContent], whose
 * refusal is a value in the retained contract rather than a fault. Everything else propagates: if
 * `can-read?` throws -- a sandboxing or tenant-scoping failure, say -- the throwable travels out of
 * this facade exactly as it travels out of a native `api/read-check` call, through the module's
 * frames, to `RingTypes`, which hands any escaping exception to the Ring `raise` continuation
 * (AAP 0.4.5). That is faithful and it is not a seam violation: a throwable passing *through* module
 * frames is not the module *naming* a Clojure type, and translating it here would invent a status
 * code the retained path never chose.
 *
 * ## The create path this facade is shaped for
 *
 * `POST /api/bookmark/{model}/{id}`, statement for statement as
 * `src/metabase/bookmarks/api.clj:53-58` issues them:
 *
 *  1. resolve the validated `{model}` path segment to a [TargetKind];
 *  2. [checkRead] on that target and id -- [AccessResult.NotFound] answers **404**,
 *     [AccessResult.Denied] answers **403** (`api/read-check`, `src/metabase/api/common.clj:333-353`);
 *  3. the module's own duplicate check -- an existing bookmark answers **400** with
 *     `"Bookmark already exists"` (`src/metabase/bookmarks/api.clj:55-57`);
 *  4. for [TargetKind.COLLECTION] **only**, [checkAllowedContent] -- [ContentCheck.Rejected] answers
 *     **400** with its message verbatim;
 *  5. insert, then read the persisted row back and return it.
 *
 * No permission check precedes validation of `model` and `id`: Malli rejects a bad model or a
 * non-positive id before the handler body runs at all (`src/metabase/bookmarks/api.clj:50-52`), so a
 * malformed request answers 400 without reaching this facade. Steps 3 and 5 are the ported module's
 * own Exposed queries; they are named here only to fix the position of steps 2 and 4 between them.
 * The orchestration lives in `backend/bookmarks` -- this documentation is the specification it is
 * written against, and it is the reason nothing in this class knows about HTTP: no status code, no
 * header, no body, no error shape.
 *
 * ## Verification
 *
 * `BoundaryFacadeParityTest` runs the 342-case matrix of AAP 0.9.1.1 against native Clojure calls --
 * 300 permission cases (five targets x five principals x six states x two arities), 30 API-key read
 * cases and 12 content-validation cases -- plus the two [currentUserId] assertions, on and off the
 * bound thread. Zero discrepancies (AAP 0.9.2, 0.10.2). Principals are established by the test bridge
 * composing the real session middleware around the comparison, so every comparison runs on a
 * genuinely bound request thread rather than on a reconstructed one.
 *
 * @see BoundaryFacade for the frozen declaration this class implements and the contract of each
 *   operation.
 * @see ClojureRuntime for the single interop primitive every call below goes through.
 */
public class BoundaryFacadeImpl : BoundaryFacade {

    // ---------------------------------------------------------------------------------------------
    // Lazily resolved handles -- five vars and the keywords they are invoked with
    // ---------------------------------------------------------------------------------------------
    //
    // `Lazy` rather than a plain `val`, for the reason the class documentation gives: construction
    // must touch nothing. The default `LazyThreadSafetyMode.SYNCHRONIZED` is correct here -- requests
    // run concurrently, and `ClojureRuntime` memoizes the underlying var handle anyway, so a lost
    // race would cost one redundant map lookup rather than a second resolution.

    /** `select-one` in `toucan2.core`; invoked 3-arity to fetch the row a permission check needs. */
    private val selectOneFn: Lazy<IFn> = lazy { ClojureRuntime.fn(TOUCAN_NAMESPACE, SELECT_ONE_VAR) }

    /** `can-read?` in `metabase.models.interface`; invoked 1-arity on a fetched instance. */
    private val canReadFn: Lazy<IFn> = lazy { ClojureRuntime.fn(MODEL_INTERFACE_NAMESPACE, CAN_READ_VAR) }

    /** `can-write?` in `metabase.models.interface`; invoked 1-arity on a fetched instance. */
    private val canWriteFn: Lazy<IFn> = lazy { ClojureRuntime.fn(MODEL_INTERFACE_NAMESPACE, CAN_WRITE_VAR) }

    /**
     * `check-allowed-content` in `metabase.collections.models.collection`; invoked 2-arity.
     *
     * Resolved from the OSS namespace deliberately, not from the enterprise one. It is a
     * `defenterprise` (`src/metabase/collections/models/collection.clj:487-491`), so the var in that
     * namespace is the dispatching entry point: it routes to
     * `metabase-enterprise.library.validation` when the `:library` feature is available and falls
     * back to the OSS no-op otherwise. Resolving the enterprise implementation directly would both
     * bypass that dispatch and fail outright on an OSS classpath.
     */
    private val checkAllowedContentFn: Lazy<IFn> =
        lazy { ClojureRuntime.fn(COLLECTION_NAMESPACE, CHECK_ALLOWED_CONTENT_VAR) }

    /** The unqualified `:id` keyword, the second argument of the `select-one` call. */
    private val idKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, ID_KEYWORD_NAME) }

    /** The unqualified `:status-code` keyword -- the only key this file reads out of `ex-data`. */
    private val statusCodeKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, STATUS_CODE_KEYWORD_NAME) }

    /**
     * The fixed `:model/CollectionBookmark` content-type keyword.
     *
     * Fixed because both retained hooks pass it literally --
     * `src/metabase/bookmarks/models/bookmark.clj:189-191` (`t2/define-before-insert`) and
     * `:193-195` (`t2/define-before-update`) -- so it is supplied inside compat and does not appear
     * on the boundary at all (AAP 0.7.5): [BoundaryFacade.checkAllowedContent] takes a collection id
     * alone.
     */
    private val collectionBookmarkKeyword: Lazy<Any> =
        lazy { ClojureRuntime.keyword(MODEL_KEYWORD_NAMESPACE, COLLECTION_BOOKMARK_MODEL_NAME) }

    /**
     * [TargetKind] to its Clojure **item** model keyword.
     *
     * This mapping lives here because it must: TargetKind.kt is not one of the five files permitted
     * to name a Clojure type, so it carries no keyword-valued property and its own documentation
     * delegates the mapping to this file. The five entries reproduce element 0 of the private
     * `lookup` map at `src/metabase/bookmarks/api.clj:27-31` -- the ITEM model in every case, never
     * the bookmark model. Substituting the bookmark model would authorize the caller against their
     * own bookmark row, which they can always read, and so grant access to the item it points at.
     */
    private val itemModelKeywords: Lazy<Map<TargetKind, Any>> = lazy {
        TargetKind.entries.associateWith { target ->
            ClojureRuntime.keyword(MODEL_KEYWORD_NAMESPACE, itemModelName(target))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Operation 1 -- identity
    // ---------------------------------------------------------------------------------------------

    /**
     * Reads `*current-user-id*` in `metabase.api.common` as it is bound **on this thread, now**.
     *
     * A deref and nothing more. The retained declaration is
     * `(def ^:dynamic ^Integer *current-user-id* "Int ID or `nil` of user associated with current API
     * call." nil)` at `src/metabase/api/common.clj:104-106`, and `metabase.models.interface` consumes
     * it exactly this way -- its `current-user-id` is a plain deref of that var
     * (`src/metabase/models/interface.clj:727-730`). Reading the same var by the same mechanism is
     * what makes this operation identical to a native call rather than merely equivalent to one.
     *
     * ### This never rebinds, and that is the architecture-deciding constraint
     *
     * The request thread already carries the binding, established before the router dispatches by
     * `wrap-current-user-info` (`src/metabase/server/middleware/session.clj:366-375`) and
     * `bind-current-user` (`:385-400`), whose private `with-current-user-for-request` macro (`:381-384`)
     * passes **the request map itself** to `do-with-current-user` in `metabase.request.session`.
     * Reading that binding is therefore correct, and rebinding it from a user id would be actively
     * wrong, because reconstruction is **provably lossy**:
     *
     *  * `with-current-user-fetch-user-for-id` (`src/metabase/request/session.clj:61-71`) selects
     *    exactly five aliased columns -- `[:id :metabase-user-id]`, `[:is_superuser :is-superuser?]`,
     *    `[:is_data_analyst :is-data-analyst?]`, `[:locale :user-locale]` and `:settings`;
     *  * `do-with-current-user` (`src/metabase/request/session.clj:36-59`) binds strictly more than
     *    that: `*is-group-manager?*` from `:is-group-manager?`, and `*current-user-permissions-set*`
     *    from a supplied `:permissions-set`, recomputing it from the user id when none was supplied.
     *    Neither key is among the five columns fetched above.
     *
     * So a rebuilt principal drops group-manager state and substitutes a recomputed permissions set
     * for the request's own. The parity matrix includes a **group manager** principal precisely
     * because reconstruction would drop that flag (AAP 0.7.3). Both of those functions are on
     * AAP 0.5.2's TEST-ONLY allow-list -- the harness needs `do-with-current-user` to construct the
     * `nil`-principal case, which by definition has no session to compose -- and neither is invoked
     * by this shipped file.
     *
     * ### Conversion
     *
     * `nil` answers `null`; there is deliberately no fallback, no "0 means anonymous" and no lookup
     * of a session elsewhere, because the test asserts this equals the var on the bound thread and
     * `null` off it. Any [Number] is accepted and narrowed, rather than casting to `Integer`
     * specifically: the var's `^Integer` hint is advice to the compiler and not an enforced type, and
     * a caller that bound a `Long` should get an answer rather than a `ClassCastException`. A value
     * that is neither `nil` nor a number is a fault in the host's binding and is reported as one --
     * answering `null` there would silently downgrade an authenticated caller to anonymous, which is
     * the one outcome worse than failing.
     *
     * @return the acting principal's user id, or `null` when the caller is unauthenticated -- which
     *   is also what this returns if it is called off the request thread, so a `null` is as likely to
     *   be a broken thread-affinity contract as an anonymous caller.
     * @throws IllegalStateException if the var holds something that is neither `nil` nor a number.
     */
    override fun currentUserId(): Int? =
        when (val bound: Any? = ClojureRuntime.deref(API_COMMON_NAMESPACE, CURRENT_USER_ID_VAR)) {
            null -> null
            is Number -> bound.toInt()
            else -> error(
                "The Clojure var $CURRENT_USER_ID_VAR in $API_COMMON_NAMESPACE holds a " +
                    "${bound.javaClass.name}, which is neither nil nor a number. The host's session " +
                    "middleware binds an Integer user id or leaves the root nil value in place, so this " +
                    "facade cannot report an identity it cannot read.",
            )
        }

    // ---------------------------------------------------------------------------------------------
    // Operation 2 -- authorization, read and write arities
    // ---------------------------------------------------------------------------------------------

    /**
     * May the acting principal *read* [target] `id`?
     *
     * Delegates to `can-read?` in `metabase.models.interface`, after establishing existence with
     * `toucan2.core/select-one`. See [decide] for the ordering, which is observable, and
     * [AccessResult] for why the answer is three-valued.
     *
     * ### A documented divergence from `api/read-check`
     *
     * The retained entry point does one thing this facade does not. On the denial path
     * (`src/metabase/api/common.clj:339-346`) it catches the 403 it just threw, logs
     * `"Read permissions failure: %s"`, publishes `:event/read-permission-failure` with
     * `{:user-id ... :object ... :has-access false}`, and rethrows. This facade **does not publish
     * that event**, and the omission is deliberate rather than overlooked: `publish-event!` in
     * `metabase.events` is not on AAP 0.5.2's exhaustive production allow-list, and this file may
     * reach nothing outside it. The justification the AAP gives is that the 0.10 gate is on the
     * allow/deny *result*, and the event is an internal audit signal rather than any part of the HTTP
     * response -- so the wire contract the pilot must preserve is unaffected. A reviewer who wants
     * that signal restored is looking at a one-line addition to the allow-list, not at a bug; what
     * must not happen is the omission going unrecorded.
     *
     * The log line is absent for the same reason, compounded by this module declaring no logging
     * dependency at all (see the file header).
     *
     * @param target the **item** model to authorize against, never the bookmark model.
     * @param id primary key of the target row; already validated positive by the caller
     *   (`src/metabase/bookmarks/api.clj:50-52`).
     * @return [AccessResult.NotFound], [AccessResult.Denied] or [AccessResult.Allowed].
     */
    override fun checkRead(target: TargetKind, id: Long): AccessResult = decide(target, id, canReadFn)

    /**
     * May the acting principal *write* [target] `id`?
     *
     * Identical to [checkRead] in every respect except the predicate: `can-write?` in
     * `metabase.models.interface` (`src/metabase/models/interface.clj:632-642`, the same
     * `{:arglists '([instance] [model pk])}` shape as `can-read?`).
     *
     * ### Implemented, asserted, and called by no endpoint -- which is correct
     *
     * AAP 0.9.3 **C-7**. The request's Interop Boundary names `can-write?`, so it exists here and
     * half of the 300-case permission matrix asserts it. But no current `/api/bookmark` code path
     * calls it, and none may start to as part of this pilot: `GET /api/bookmark` is user-scoped SQL
     * with no per-item check (`src/metabase/bookmarks/api.clj:37-42`),
     * `DELETE /api/bookmark/{model}/{id}` deletes by `(user_id, item_id)` with no permission call at
     * all and returns 204 whether or not a row matched (`:64-74`), and `POST` uses the read arity
     * because `api/read-check` is what the retained handler calls (`:54`). This is a fidelity pilot:
     * adding enforcement where the baseline has none would change observable behaviour and fail the
     * gates this work exists to satisfy. Do not wire this method into `DELETE` believing the gap is
     * an oversight -- it is the baseline, and changing it is a follow-on decision with its own
     * approval.
     *
     * @param target the **item** model to authorize against, exactly as for [checkRead].
     * @param id primary key of the target row.
     * @return the same three-valued decision [checkRead] returns.
     */
    override fun checkWrite(target: TargetKind, id: Long): AccessResult = decide(target, id, canWriteFn)

    // ---------------------------------------------------------------------------------------------
    // Operation 3 -- collection content validation
    // ---------------------------------------------------------------------------------------------

    /**
     * Runs the retained collection content check for a would-be collection bookmark.
     *
     * Invokes `check-allowed-content` in `metabase.collections.models.collection` with two arguments:
     * the fixed `:model/CollectionBookmark` content type (see [collectionBookmarkKeyword]) and
     * [collectionId]. A normal return -- of any value, and both implementations return `true` -- is
     * [ContentCheck.Ok]; a `clojure.lang.ExceptionInfo` carrying `:status-code` 400 is translated to
     * [ContentCheck.Rejected] by [translateRejection].
     *
     * ### What is behind the var
     *
     * A `defenterprise` with two implementations, and the facade must not care which one answers:
     *
     *  * **OSS** -- `src/metabase/collections/models/collection.clj:487-491`, arity
     *    `[_model-type _collection-id]`, body `true`. Because the enterprise definition declares
     *    `:feature :library`, `defenterprise` falls back to this no-op when that feature is off, so
     *    both of those legs always yield [ContentCheck.Ok].
     *  * **Enterprise** -- `enterprise/backend/src/metabase_enterprise/library/validation.clj:23-36`.
     *    Guarded by `(when collection-id ...)`, it reads the target collection's `:type`, looks that
     *    type up in a private content-spec map keyed by the three Library collection types, and
     *    throws when the content type being added is not permitted there. An ordinary collection has
     *    no entry in that map and falls through to [ContentCheck.Ok].
     *
     * ### Why the ported module calls this explicitly
     *
     * Toucan applies the check through a `before-insert` hook, so the retained handler never calls it
     * by name. Exposed has no lifecycle hook (AAP 0.7.5), so the module invokes it explicitly in its
     * create sequence -- for [TargetKind.COLLECTION] targets only, after the duplicate check and
     * before the insert.
     *
     * @param collectionId the collection the bookmark would be created against -- the value the
     *   retained hook reads from the bookmark's `:collection_id`.
     * @return [ContentCheck.Ok] to proceed, or [ContentCheck.Rejected] whose message the caller
     *   returns verbatim as the body of a 400.
     * @throws ExceptionInfo rethrown unchanged when the refusal is not the 400 this operation is
     *   defined to translate; see [translateRejection].
     */
    override fun checkAllowedContent(collectionId: Long): ContentCheck =
        try {
            checkAllowedContentFn.value.invoke(collectionBookmarkKeyword.value, collectionId)
            ContentCheck.Ok
        } catch (rejection: ExceptionInfo) {
            // Narrowly typed on purpose. Catching `Exception` or `Throwable` here would convert a
            // genuine bug -- an unloadable namespace, a failed database read inside the enterprise
            // implementation -- into a 400 validation message shown to the user, which is both a
            // wrong status and a misleading body. This file is one of the five permitted to name
            // `clojure.lang.ExceptionInfo`, so the specific type is available and is used.
            translateRejection(rejection)
        }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    /**
     * The shared body of [checkRead] and [checkWrite]: fetch, then ask -- in that order.
     *
     * This reproduces `api/read-check` (`src/metabase/api/common.clj:333-353`), whose one-argument
     * arity runs `(check-404 obj)` and only then `(check-403 (mi/can-read? obj))`, and whose
     * two-argument arity is literally `(read-check (t2/select-one entity :id id))` (`:349-350`) -- the
     * form the retained create path calls with the resolved item model
     * (`src/metabase/bookmarks/api.clj:53-54`). So:
     *
     *  1. `select-one` on the item model keyword for [target], with `:id` and [id]. A falsey result
     *     short-circuits to [AccessResult.NotFound] and the predicate is **not invoked** -- which is
     *     what `check-404` firing first means, and is asserted by inspection as well as by the parity
     *     matrix. `select-one` returns an instance or `nil` in practice, but the test applied here is
     *     `check-404`'s own falsey test rather than a null check, so a `false` would be treated the
     *     same way the retained code treats it.
     *  2. the permission multimethod, dispatched on the **instance** just fetched.
     *
     * ### Two shapes this deliberately does not use
     *
     * **Not the two-arity `[model pk]` predicate.** Both multimethods publish
     * `{:arglists '([instance] [model pk])}` (`src/metabase/models/interface.clj:620-630` and
     * `:632-642`), and that arity looks like a one-call answer. It collapses "absent" and "denied"
     * into a single `false`, destroying exactly the 404-versus-403 split [AccessResult] exists to
     * carry -- every request for a non-existent card would answer 403. The two steps must not be
     * simplified into one call.
     *
     * **Not `metabase.permissions.core`.** These two multimethods live only on
     * `metabase.models.interface`; the permissions module does not re-export them (verified: zero
     * occurrences of either name in `src/metabase/permissions/core.clj`). Reaching for the
     * permissions namespace is the natural wrong guess, and it would resolve an unbound var.
     *
     * ### Why the predicate arrives as a `Lazy`
     *
     * Passing `Lazy<IFn>` rather than `IFn` keeps var resolution *inside* the ordering: a target that
     * does not exist is answered without resolving -- or loading the namespace behind -- a predicate
     * that will never be invoked. It also keeps both arities on one code path, so the read and write
     * halves of the parity matrix cannot drift apart.
     *
     * @param target the item model to fetch and authorize.
     * @param id primary key of the target row, passed through to Clojure unnarrowed (see
     *   [itemModelKeywords] for which model is used and why).
     * @param permission the memoized permission multimethod to dispatch, forced only once a row has
     *   been found.
     */
    private fun decide(target: TargetKind, id: Long, permission: Lazy<IFn>): AccessResult {
        // The id is handed over as the `Long` the boundary declares, with no narrowing to `Int`.
        // Narrowing could wrap a large id into a different, existing one -- a wrong-row answer on a
        // permission path -- and JDBC binds a Long against an `integer` column happily on all three
        // supported application databases. The retained path is no stricter: Malli's `PositiveInt`
        // admits any positive integer and passes on whatever it read.
        val instance: Any? = selectOneFn.value.invoke(
            itemModelKeywords.value.getValue(target),
            idKeyword.value,
            id,
        )
        if (!isClojureTruthy(instance)) {
            return AccessResult.NotFound
        }
        val verdict: Any? = permission.value.invoke(instance)
        return if (isClojureTruthy(verdict)) AccessResult.Allowed else AccessResult.Denied
    }

    /**
     * Translates a refusal from `check-allowed-content` into a [ContentCheck], or rethrows it.
     *
     * The throw shape is the one detail that must not be approximated. The enterprise implementation
     * throws `(ex-info error-message {:status-code 400})` at
     * `enterprise/backend/src/metabase_enterprise/library/validation.clj:33` and again at `:35`:
     * **the human-readable text is the exception message, and `ex-data` carries only
     * `:status-code`**. So the message is read from the exception's own message -- the value
     * `ex-message` returns -- and `ex-data` is consulted for nothing but the status. A facade that
     * looked for a message key in `ex-data` would find none and would produce a 400 with an empty
     * body, which is the contract break [ContentCheck] exists to prevent.
     *
     * The message is **propagated, never matched**. Four distinct strings are reachable in that file
     * (`:13`, `:17`, `:21`, and `:35`, which fires only for a `:table` content type and so cannot
     * occur on this call path); none is written into Kotlin and none is compared against a known set,
     * so a wording change on the retained side needs no change here.
     *
     * ### Anything that is not a translatable 400 is rethrown
     *
     * This operation's contract is "reject with a 400 message". A refusal carrying any other status
     * is a different failure wearing the same exception type, and swallowing it would mask it as a
     * validation message the user cannot act on -- so it propagates, cause and stack trace intact,
     * to the host's own error handling. The same applies to a 400 with no message: there is nothing
     * to propagate verbatim, and inventing a body -- an empty string, or text authored on this side
     * of the seam -- is precisely the fabrication the message contract forbids. Neither branch is
     * reachable from the retained implementation as it stands, which is the point: they exist so that
     * a future change over there surfaces as a loud failure rather than as a quietly wrong 400.
     */
    private fun translateRejection(rejection: ExceptionInfo): ContentCheck {
        // Clojure reads an integer literal as a Long, so `{:status-code 400}` yields java.lang.Long
        // rather than Integer. Comparing through `Number.toInt()` is what makes this read work for
        // either, instead of failing a cast that looks obviously correct.
        val status: Int? = (rejection.data?.valAt(statusCodeKeyword.value) as? Number)?.toInt()
        val message: String? = rejection.message
        if (status != CONTENT_REJECTION_STATUS || message == null) {
            throw rejection
        }
        return ContentCheck.Rejected(message)
    }

    /**
     * Clojure truthiness: everything except `nil` and `false` is true.
     *
     * ### Not a cast
     *
     * `can-read?` and `can-write?` are open multimethods whose implementations are free to return any
     * truthy value -- a permissions set, a map, a non-empty collection -- and `(constantly true)` is
     * only the most common of them (`src/metabase/models/interface.clj:620-630`). An `as Boolean`
     * would throw `ClassCastException` on a perfectly valid truthy answer, and `as? Boolean == true`
     * would read one as *denied*: a false negative on a permission path, where the caller sees 403
     * and the retained code allows. `check-403` (`src/metabase/api/common.clj:285-288`) applies this
     * same falsey test through `check`, so reproducing it is fidelity rather than defensiveness.
     *
     * ### Not an equality test either, and this one is load-bearing
     *
     * The obvious spelling -- `value != null && value != false` -- is wrong in a way that only shows
     * up at runtime, on the value this function is most often handed. Kotlin compiles `value != false`
     * to `Intrinsics.areEqual`, which calls the **receiver's own** `equals`, and a Toucan 2 instance
     * implements `equals` in Clojure: with Toucan 2 1.0.572 (`deps.edn`) that implementation raises
     * `clojure.lang.ArityException: Wrong number of args (2) passed to: toucan2.instance/instance?`.
     * Observed, not theorised -- it was thrown by `decide` against a real fetched row while this file
     * was being validated. Asking an arbitrary Clojure value whether it *equals* `false` is simply
     * the wrong question.
     *
     * The right instrument is a type test, which is what Clojure itself uses:
     * `clojure.lang.RT.booleanCast(Object)` returns the boolean's own value when the argument is a
     * `Boolean` and `arg != null` otherwise. The `when` below is that, expressed in Kotlin -- a null
     * check and an `instanceof`, with no method dispatched on the value.
     */
    private fun isClojureTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        else -> true
    }

    /**
     * The Clojure item-model name for [target], as it appears after `:model/`.
     *
     * An exhaustive `when` over the enum rather than a map literal, so that adding a sixth
     * [TargetKind] is a compile error here instead of a `NoSuchElementException` on the first request
     * for it. The five values are element 0 of each entry of the private `lookup` map at
     * `src/metabase/bookmarks/api.clj:27-31`.
     */
    private fun itemModelName(target: TargetKind): String = when (target) {
        TargetKind.CARD -> "Card"
        TargetKind.DASHBOARD -> "Dashboard"
        TargetKind.COLLECTION -> "Collection"
        TargetKind.DOCUMENT -> "Document"
        TargetKind.EXPLORATION -> "Exploration"
    }

    /**
     * Every retained name this class touches, in one place.
     *
     * Constants rather than inline strings so that the whole sanctioned surface can be read off one
     * screen and checked against AAP 0.5.2's production allow-list -- which is the audit this file
     * exists to make cheap.
     */
    private companion object {

        /** Namespace of the identity var. */
        const val API_COMMON_NAMESPACE: String = "metabase.api.common"

        /** The per-request identity var; `src/metabase/api/common.clj:104-106`. */
        const val CURRENT_USER_ID_VAR: String = "*current-user-id*"

        /** Namespace of both permission multimethods -- NOT `metabase.permissions.core`. */
        const val MODEL_INTERFACE_NAMESPACE: String = "metabase.models.interface"

        /** Read predicate; `src/metabase/models/interface.clj:620-630`. */
        const val CAN_READ_VAR: String = "can-read?"

        /** Write predicate; `src/metabase/models/interface.clj:632-642`. */
        const val CAN_WRITE_VAR: String = "can-write?"

        /** Toucan 2's public API namespace. */
        const val TOUCAN_NAMESPACE: String = "toucan2.core"

        /**
         * The one Toucan var this file uses. AAP 0.2.2 keeps this statement on Toucan by design: it
         * is the existence lookup the boundary performs while resolving a permission target, so it
         * belongs to the retained side rather than to the ported module's Exposed layer.
         */
        const val SELECT_ONE_VAR: String = "select-one"

        /** Namespace of the OSS `defenterprise` entry point for the content check. */
        const val COLLECTION_NAMESPACE: String = "metabase.collections.models.collection"

        /** The content check; `src/metabase/collections/models/collection.clj:487-491`. */
        const val CHECK_ALLOWED_CONTENT_VAR: String = "check-allowed-content"

        /** Keyword namespace shared by every Toucan model keyword, as in `:model/Card`. */
        const val MODEL_KEYWORD_NAMESPACE: String = "model"

        /** Content type both retained hooks pass literally; `bookmarks/models/bookmark.clj:189-195`. */
        const val COLLECTION_BOOKMARK_MODEL_NAME: String = "CollectionBookmark"

        /** Primary-key keyword used by the existence lookup. */
        const val ID_KEYWORD_NAME: String = "id"

        /** The only `ex-data` key this file reads. */
        const val STATUS_CODE_KEYWORD_NAME: String = "status-code"

        /**
         * The one status this facade translates into a [ContentCheck.Rejected].
         *
         * `enterprise/backend/src/metabase_enterprise/library/validation.clj:33,35` throw with
         * exactly this status; anything else is rethrown (see [translateRejection]).
         */
        const val CONTENT_REJECTION_STATUS: Int = 400
    }
}


