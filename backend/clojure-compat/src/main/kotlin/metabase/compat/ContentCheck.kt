/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/ContentCheck.kt
 *
 * One of the eight frozen `metabase.compat` SPI types (AAP 0.2.4, 0.9.1.1). Its package and simple
 * name are entries in the allow-list that the root build's bytecode reference check gates the
 * `:bookmarks` module on, so neither can change here without changing that allow-list too.
 *
 * Deliberately import-free, and that is an invariant rather than a coincidence. AAP 0.4.1 permits a
 * retained-side type to be named only in `ClojureRuntime.kt`, `RingTypes.kt`, `BoundaryFacadeImpl.kt`,
 * `RingEntryPoint.kt` and `ScopeGuard.kt`; this file is not one of them. The exception the retained
 * implementation throws is therefore caught and translated *inside* compat, and what a ported module
 * sees is this type and nothing else -- which is the "no Clojure value crosses the seam" rule of
 * AAP 0.2.4 made true for this one operation.
 */

package metabase.compat

/**
 * Outcome of the third Interop Boundary operation: **collection content validation**.
 *
 * `BoundaryFacade.checkAllowedContent(collectionId)` answers with one of exactly two values, and this
 * type is the only shape in which the retained implementation's answer reaches a ported module.
 *
 * ## Why a third operation exists at all
 *
 * The request scoped the facade to "exactly" two capabilities -- current-user lookup and a permission
 * check. `check-allowed-content` fits neither: it runs on collection-bookmark create and, when it
 * refuses, produces an **HTTP 400 carrying a human-readable message**. AAP 0.9.3 C-8 records the
 * decision to expose it as a third operation anyway, because omitting it "would silently drop an
 * enterprise validation the current code enforces". Folding it into the permission result instead
 * would have turned a 400 with a message into a 403 without one -- a break of the frozen
 * `/api/bookmark` contract (AAP 0.9.2), not a simplification of it.
 *
 * ## What it wraps
 *
 * `check-allowed-content` is a `defenterprise` with two implementations:
 *
 *  * **OSS** -- `src/metabase/collections/models/collection.clj:487-491`. Arity 2
 *    (`[_model-type _collection-id]`), body `true`: a no-op. Because the enterprise definition
 *    declares `:feature :library`, `defenterprise` also falls back to this no-op when that feature is
 *    not enabled. Both of those legs therefore always yield [Ok].
 *  * **Enterprise** -- `enterprise/backend/src/metabase_enterprise/library/validation.clj:23-36`.
 *    Guarded by `(when collection-id ...)`, it reads the target collection's `:type` with
 *    `t2/select-one-fn`, looks that type up in a private content-spec map keyed by the three Library
 *    collection types, and throws when the content type being added is not permitted there. An
 *    ordinary collection has no entry in that map, and a nil collection id never gets past the guard;
 *    both fall through and yield [Ok].
 *
 * ## The translation contract -- the one detail that must not be approximated
 *
 * The enterprise implementation throws `(ex-info error-message {:status-code 400})`, at :33 and again
 * at :35. **The human-readable text is the exception message; `ex-data` carries only
 * `:status-code`.** So [Rejected.message] must be populated from `ex-message`, **never** from
 * `ex-data`: there is no message key in `ex-data` to read, and a facade that looks there yields a
 * [Rejected] with no text and, downstream, a 400 with an empty body -- the exact contract break this
 * type exists to prevent.
 *
 * The message is **propagated, not matched**. Four distinct strings are reachable in the enterprise
 * file -- the Library-collection refusal (:13), the 'Data' collection refusal (:17), the 'Metrics'
 * collection refusal (:21), and a fourth (:35) that fires only for a `:table` content type and so
 * cannot occur on this call path. None of them is written into Kotlin and none is compared against a
 * known set: the facade carries through whatever `ex-message` returned, so a wording change on the
 * retained side needs no change here and cannot desynchronise the two implementations.
 *
 * ## Why there is no content-type member
 *
 * `check-allowed-content` takes a content type *and* a collection id, but the bookmarks call site
 * supplies a fixed keyword for the first: `src/metabase/bookmarks/models/bookmark.clj` passes
 * `:model/CollectionBookmark` on both hooks -- `t2/define-before-insert` (:189-191) and
 * `t2/define-before-update` (:193-195). Because it is fixed, `BoundaryFacadeImpl` supplies it
 * internally and the boundary operation takes a **collection id alone** (AAP 0.7.5). Nothing on this
 * type names or carries a content type, and nothing should: a member no caller can vary is a member
 * two implementations can disagree about.
 *
 * ## How a module consumes it
 *
 * [Ok] means proceed. [Rejected] means answer **400 with [Rejected.message] verbatim**. The status is
 * always 400, which is why it is the caller's concern rather than a member of this type.
 *
 * Toucan applies the check through a `before-insert` hook, so the retained implementation never calls
 * it explicitly. Exposed has no lifecycle hook, so the ported module invokes it explicitly in its
 * create sequence -- for `COLLECTION` targets only, after the duplicate check and before the insert
 * (AAP 0.4.3, 0.9.1.1).
 *
 * ## What the fidelity gate actually measures
 *
 * Twelve content-validation cases in the boundary parity matrix (AAP 0.9.1.1, 0.10.2) assert this
 * value against a native call with zero tolerance: the three Library collection types plus an ordinary
 * collection, each under the enterprise implementation with the feature enabled, with it disabled, and
 * under the OSS no-op. Two of those three conditions yield [Ok] for every collection, so an
 * implementation that always answered [Ok] would still pass eight of the twelve. The four
 * enabled-enterprise cases -- and specifically the exact text they compare -- are the whole gate.
 */
sealed interface ContentCheck {

    /**
     * The content is permitted: the module proceeds with the insert.
     *
     * Returned whenever the retained call completed without throwing. That covers the OSS no-op, the
     * feature-disabled fallback, an ordinary collection with no content spec, a nil collection id, and
     * a Library collection that does permit this content type. There is nothing to carry, so this is
     * an `object` rather than a class, and callers compare it by identity.
     */
    object Ok : ContentCheck

    /**
     * The content is refused: the module answers HTTP 400 with [message] verbatim.
     *
     * A `data class` on purpose, unlike the plain request and response carriers in this package: the
     * twelve parity cases compare a facade result against a native one for equality, and structural
     * equality over the message string is exactly the comparison they need.
     *
     * It carries the message and deliberately nothing else -- no status (always 400, and the
     * caller's concern), no cause and no exception. Holding the thrown value would put a
     * retained-side type on this side of the seam, which AAP 0.4.1 forbids in this file, and would
     * put a mutable stack trace inside a value the parity matrix compares for equality.
     *
     * @property message the refusal text, read from the thrown exception's *message* (`ex-message`)
     *   and never from its `ex-data`, which carries only `:status-code`. Passed through unaltered:
     *   not normalised, not translated, not matched against a known set.
     */
    data class Rejected(val message: String) : ContentCheck   // caller returns 400 with this text
}
