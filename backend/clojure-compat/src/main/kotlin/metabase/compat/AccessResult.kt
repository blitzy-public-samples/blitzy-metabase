/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/AccessResult.kt
 *
 * One of the eight types that make up the `metabase.compat` module SPI -- the only names a ported
 * Kotlin module is permitted to reference (AAP 0.2.4). That allow-list is enforced on compiled
 * bytecode by `:verifySeamBytecode` in `backend/build.gradle.kts`, which reads the constant pool of
 * every `:bookmarks` class and fails the build on any other `metabase.compat.*` name. Renaming this
 * type, moving it out of this package, or nesting it differently therefore breaks the ported
 * module's build rather than merely this module's compilation.
 *
 * The declaration below is reproduced from AAP 0.9.1.1 exactly as that section prints it, and it is
 * frozen: no fourth member, no payload on any member, no `isAllowed` convenience property and no
 * `toHttpStatus()` helper. Turning a result into a status code is the job of
 * `BookmarkExceptionHandler` in `backend/bookmarks`; doing it here would both extend a frozen type
 * and pull an HTTP concern into the host adapter, which owns no wire format.
 *
 * This file names no Clojure type. AAP 0.4.1 permits those in exactly five files of this module --
 * `ClojureRuntime`, `RingTypes`, `BoundaryFacadeImpl`, `RingEntryPoint` and `ScopeGuard` -- and
 * this is not one of them. Clojure vars are named below only in prose, as citations of the retained
 * behaviour this type reproduces: there is no import, no qualified reference and no reflective
 * string literal anywhere in the file.
 */

package metabase.compat

/**
 * The three-valued answer a [BoundaryFacade] permission check gives about one target row.
 *
 * ## Why three values and not a `Boolean`
 *
 * The retained authorization entry point is `metabase.api.common/read-check`
 * (`src/metabase/api/common.clj:333-353`). Its one-argument arity runs two checks, in this order:
 *
 *  1. `(check-404 obj)` -- throws **404** when the object is `nil` or `false`
 *     (`src/metabase/api/common.clj:267-272`);
 *  2. `(check-403 (mi/can-read? obj))` -- throws **403** when the permission predicate is falsey
 *     (`src/metabase/api/common.clj:285-288`).
 *
 * Its two-argument arity is `(read-check (t2/select-one entity :id id))`
 * (`src/metabase/api/common.clj:349-350`), which is the form `POST /api/bookmark/{model}/{id}`
 * calls with the resolved item model (`src/metabase/bookmarks/api.clj:53-54`). "Absent" therefore
 * produces a 404 and "present but not permitted" produces a 403, and the order between them is
 * observable to every caller.
 *
 * A Boolean facade cannot carry that split. As AAP 0.9.1.1 puts it: a plain `false` for both
 * outcomes would turn every request for a non-existent card into a 403. Hence three values, one per
 * observable outcome, and no collapsing of two of them into one.
 *
 * ## Why the implementation cannot lean on the two-arity permission predicate
 *
 * `metabase.models.interface/can-read?` publishes `{:arglists '([instance] [model pk])}`
 * (`src/metabase/models/interface.clj:620-630`; `can-write?` has the same shape at
 * `src/metabase/models/interface.clj:632-642`). The `[model pk]` arity looks like a one-call answer
 * and must not be used alone, because it yields a single boolean and so collapses "absent" and
 * "denied" into one `false` -- exactly the loss this type exists to prevent. `BoundaryFacadeImpl`
 * therefore performs the `toucan2.core/select-one` itself, returns [NotFound] when nothing came
 * back, and dispatches `can-read?` / `can-write?` on the returned **instance** so the retained
 * multimethod resolves on the real model, under the caller's existing thread bindings
 * (AAP 0.2.4: delegate decisions, never replicate them).
 *
 * This type models the *decision* and nothing else. The retained `read-check` also logs and
 * publishes `:event/read-permission-failure` on the denial path before rethrowing
 * (`src/metabase/api/common.clj:339-346`); reproducing side effects of that kind is
 * `BoundaryFacadeImpl`'s concern, not this contract's.
 *
 * ## Consumers, exhaustiveness and verification
 *
 * All three implementations are nested in this file and the interface is `sealed`, so a `when` over
 * an `AccessResult` in `backend/bookmarks` is exhaustive without an `else` branch. Adding a member,
 * or adding an implementation outside this file, silently costs downstream code that property.
 *
 * Exactly one request path consumes an `AccessResult` in anger: `POST /api/bookmark/{model}/{id}`,
 * which maps [NotFound] to 404 and [Denied] to 403 *before* the duplicate-bookmark 400 is
 * considered (AAP 0.4.3, 0.9.1.1). `GET /api/bookmark` is user-scoped SQL and `DELETE` is scoped by
 * `user_id`, neither with a permission call (`src/metabase/bookmarks/api.clj:37-42,64-74`), so
 * fidelity means reproducing that absence too; `BoundaryFacade.checkWrite` exists because the
 * request named `can-write?` and is asserted in the parity matrix, but no endpoint calls it
 * (AAP 0.9.3 C-7).
 *
 * Fidelity is measured, not asserted: the 342-case matrix in
 * `backend/clojure-compat/src/test/kotlin/metabase/compat/BoundaryFacadeParityTest.kt` compares the
 * exact three-valued result against a native Clojure call for every combination of target,
 * principal and state, with zero discrepancies permitted (AAP 0.9.2, 0.10.2).
 *
 * @see BoundaryFacade for the operations that return these values.
 * @see TargetKind for the models a check can be made against.
 */
sealed interface AccessResult {

    /**
     * No row with the requested id exists for the requested [TargetKind].
     *
     * The caller returns **404**. This is the outcome of `check-404` firing first, before any
     * permission predicate is consulted, so it is reported even to a principal who would have been
     * denied had the row existed -- which is precisely what the retained implementation does.
     */
    object NotFound : AccessResult   // no such row -> caller returns 404

    /**
     * The row exists, but the acting principal may not read (or write) it.
     *
     * The caller returns **403**. This is `check-403` firing on a falsey `can-read?` / `can-write?`
     * for an instance that was successfully fetched.
     */
    object Denied   : AccessResult   // exists, not permitted -> caller returns 403

    /**
     * The row exists and the acting principal is permitted; the caller proceeds.
     *
     * Deliberately carries **no payload**. The instance the facade resolved in order to reach this
     * answer is a Clojure value, and no Clojure value crosses the seam (AAP 0.2.4) -- attaching it
     * here would hand `backend/bookmarks` a Clojure runtime object and break the very invariant the
     * bytecode check enforces. Nor is it needed: the create path re-reads everything it returns
     * through its own Exposed queries.
     */
    object Allowed  : AccessResult
}
