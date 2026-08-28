/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/TargetKind.kt
 *
 * One of the EIGHT frozen SPI types of `metabase.compat` -- the only types a ported Kotlin module may
 * reference across the interop seam (AAP 0.2.4). That allow-list is enforced on bytecode rather than on
 * imports: `backend/build.gradle.kts` reads the constant pool of every class a ported module compiles and
 * fails the build on any `metabase.compat.*` name outside the eight. `TargetKind` is one of the eight, and
 * `backend/bookmarks` references it, which makes the two constraints below contractual rather than
 * stylistic.
 *
 *   1. THE DECLARATION IS FROZEN. One enum, five members, nothing else: no constructor parameter, no
 *      property, no companion object, no conversion helper, no nested type. A ported module compiles
 *      against this type and the fidelity gates of AAP 0.10 measure its shape, so anything added here
 *      widens the boundary the pilot exists to keep narrow.
 *
 *   2. NO CLOJURE TYPE MAY BE NAMED HERE. AAP 0.4.1 confines Clojure types to five files inside this
 *      module -- ClojureRuntime.kt, RingTypes.kt, BoundaryFacadeImpl.kt, RingEntryPoint.kt and
 *      ScopeGuard.kt -- and this is not one of them. In particular the members carry no keyword-valued
 *      constructor parameter, and this file imports nothing at all. The member-to-model mapping belongs
 *      in BoundaryFacadeImpl.kt, which is permitted to name Clojure types; the model keywords appear in
 *      the documentation below as prose, and only as prose.
 *
 * No user-specified rules were provided for this project (`review_rules` reports exactly that), so no
 * rule governs this file. What binds instead is the AAP: 0.9.2's verbatim Interop Boundary clause, 0.2.4's
 * "delegate decisions, never replicate them", and the frozen facade signature of 0.9.1.1.
 */

package metabase.compat

/**
 * The authorization-target vocabulary of the interop boundary: the five kinds of thing a bookmark can
 * point at.
 *
 * A ported module names the *target* of a permission question with this enum and hands the whole question
 * to retained Clojure through `BoundaryFacade.checkRead` / `BoundaryFacade.checkWrite`. That is the entire
 * purpose of the type: the module can ask "may the caller read card 42?" without naming a Clojure model
 * keyword, without holding a Clojure value, and -- decisively -- without restating one line of permission
 * logic of its own.
 *
 * ## Source of truth
 *
 * The private `lookup` map at `src/metabase/bookmarks/api.clj:25-31`, documented there as "Lookup map from
 * model as a string to `[model bookmark-model item-id-key]`". Its five entries, verified against that file:
 *
 * | Wire string     | Item model (element 0) | Bookmark model (element 1)   | Item-id column (element 2) |
 * |-----------------|------------------------|------------------------------|----------------------------|
 * | `"card"`        | `:model/Card`          | `:model/CardBookmark`        | `:card_id`                 |
 * | `"dashboard"`   | `:model/Dashboard`     | `:model/DashboardBookmark`   | `:dashboard_id`            |
 * | `"collection"`  | `:model/Collection`    | `:model/CollectionBookmark`  | `:collection_id`           |
 * | `"document"`    | `:model/Document`      | `:model/DocumentBookmark`    | `:document_id`             |
 * | `"exploration"` | `:model/Exploration`   | `:model/ExplorationBookmark` | `:exploration_id`          |
 *
 * ## Every member denotes the ITEM model -- never the bookmark model
 *
 * [CARD] means `:model/Card`, the bookmarked card. It does **not** mean `:model/CardBookmark`, the row that
 * records the bookmark; likewise for the other four. Reading that column of the table instead of the first
 * would be a permission bug, not a naming quibble, and the retained code is unambiguous about which one is
 * authorized:
 *
 *  - the handler destructures `[item-model bookmark-model item-key]` out of the lookup map and calls
 *    `(api/read-check item-model id)` -- the ITEM model -- at `src/metabase/bookmarks/api.clj:54`;
 *  - `api/read-check` (`src/metabase/api/common.clj:333-353`) resolves that id to an instance with
 *    `toucan2.core/select-one`, throws 404 when the row is absent, and only then dispatches
 *    `metabase.models.interface/can-read?` on the instance it resolved. The answer therefore depends
 *    entirely on WHICH model was named -- the dispatch value is the instance;
 *  - `can-read?` for a card routes through parent-collection inheritance, collection-id-only read models,
 *    dashboard-internal cards, tenant scoping and sandboxing. A bookmark row carries none of that: it is
 *    scoped by `user_id` and its owner can always read it, so substituting it would authorize the caller
 *    against their own bookmark and grant access to the item it points at.
 *
 * Elements 1 and 2 of each lookup entry -- the bookmark model and the item-id column -- are the ported
 * module's own concern, since its duplicate check, insert and delete all address the bookmark table
 * directly. They are deliberately absent from this type, which speaks only about authorization.
 *
 * ## Why five members and not three
 *
 * The runtime `Models` schema is `[:enum "card" "dashboard" "collection" "document" "exploration"]`
 * (`src/metabase/bookmarks/api.clj:14-17`), and the lookup map binds all five. The port request named only
 * card, dashboard and collection; AAP 0.9.3 C-4 resolves that conflict in favour of the code, because
 * three members would reject `POST /api/bookmark/document/:id` and `POST /api/bookmark/exploration/:id`
 * with a validation error on requests the retained implementation accepts -- an outright REST-parity
 * failure. (The namespace docstring at `src/metabase/bookmarks/api.clj:2-6` still says "three tables"; it
 * is stale prose, and the schema is authoritative.)
 *
 * These five are also one axis of the Interop Boundary fidelity matrix -- five targets x five principals x
 * six states x two arities is 300 of its 342 cases -- so a missing member would silently shrink that gate
 * rather than fail it.
 *
 * ## Naming and ordering
 *
 * Member names are the upper-cased forms of the wire strings, declared in the order the `Models` schema
 * lists them, so a controller that has already validated its `{model}` path segment can reach the member
 * from that segment without a lookup table of its own. That conversion is **not** implemented here: a
 * helper on this type would pull wire-format parsing, request validation and their error contract into a
 * boundary type whose single job is to name a target.
 *
 * ## Scope -- bookmarks' vocabulary, not a universal one
 *
 * These five members are the bookmarks module's authorization targets, and AAP 0.9.1.3 is explicit that
 * they do not generalize. What this pilot offers a later module unchanged is the build, the child-first
 * classloader, the Ring entry point, the scope guard, the Ring conversion and the identity operation; the
 * authorization target vocabulary is extended per module. A second ported module with different permission
 * targets adds its own enum and the corresponding `checkRead`/`checkWrite` overload -- "a compat change,
 * small and additive, but a compat change". The plan makes no claim that a later module plugs in with no
 * compat edit at all, so this type should not be widened in anticipation of one.
 *
 * @see BoundaryFacade for the operations that consume a target, and for the three-valued result that keeps
 * the 404-before-403 ordering of `api/read-check` observable to the caller.
 */
enum class TargetKind { CARD, DASHBOARD, COLLECTION, DOCUMENT, EXPLORATION }
