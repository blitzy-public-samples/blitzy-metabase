/*
 * metabase.compat.HostRequest
 *
 * The Java-neutral inbound request that crosses the interop seam from the retained host
 * application into a ported Kotlin module.
 *
 * This is one of the EIGHT frozen SPI types of `metabase.compat` -- ModuleHandler,
 * HostServices, HostRequest, HostResponse, BoundaryFacade, TargetKind, AccessResult and
 * ContentCheck (AAP 0.2.4, 0.4.5). Two consequences follow, and both are mechanical rather
 * than matters of taste:
 *
 *   1. THE SIGNATURE BELOW IS FROZEN. `backend/build.gradle.kts` runs a bytecode
 *      constant-pool reference check that fails a ported module's build on any
 *      `metabase.compat` reference outside those eight names, and the ported module's
 *      servlet adapter compiles against these five members by name. Renaming, reordering,
 *      retyping or ADDING a member is therefore not a local edit: it breaks a different
 *      module's build. It also perturbs the content-derived publication version that the
 *      root build computes by hashing this tree's sources -- a string written literally
 *      into `deps.edn` and re-checked in CI -- so even a cosmetic rewrite has a cost
 *      outside this directory (AAP 0.6.3).
 *   2. THIS FILE NAMES NO HOST-RUNTIME TYPE. Exactly five files in this package
 *      legitimately hold them -- ClojureRuntime, RingTypes, BoundaryFacadeImpl,
 *      RingEntryPoint and ScopeGuard (AAP 0.4.1) -- and this is not one of them. That is
 *      the entire point of the type: a module holding only a `HostRequest` has nothing to
 *      reach a host-runtime value with.
 *
 * The single import is `java.io.InputStream`. This module's compile classpath carries the
 * Kotlin standard library and a compile-only host runtime and nothing else -- no Spring, no
 * servlet API, no persistence library, no JSON library -- so anything further could not
 * compile here even if it were wanted.
 */

package metabase.compat

import java.io.InputStream

/**
 * An inbound HTTP request, reduced to the five values a ported module actually needs.
 *
 * `RingTypes` in this package is the ONLY place a `HostRequest` is constructed. It reads the
 * host's own request representation, converts it, and hands the result to the module's
 * `ModuleHandler.handle`. Nothing on the module side of the seam ever sees that
 * representation: no Clojure value -- nothing from the retained runtime's own `lang` types --
 * crosses into a ported module, which is what turns "the module never holds a host value"
 * from a promise into a claim a compiler and a bytecode scan can check (AAP 0.2.4). The same
 * property is why the Interop Boundary holds at all: a module that cannot name a host type
 * cannot call `permissions`, `session`, `users` or the app-db core behind the facade's back
 * (AAP 0.9.2).
 *
 * The contract most easily got wrong is [pathInfo], which is ALREADY RELATIVE to the route
 * prefix the module is mounted at. Read its documentation before writing a single handler
 * mapping against it; getting it wrong costs every endpoint a 404 and says nothing about why
 * (AAP 0.7.4).
 *
 * An instance is single-use and single-threaded. It describes one host request being handled
 * synchronously, on the thread the host was already executing, and it is discarded when
 * `handle` returns -- so [body] is readable once, and every property is to be treated as
 * read-only. Nothing here is defensively copied.
 *
 * This is a plain class and deliberately not a `data class`: value equality over an
 * [InputStream] would compare stream identity while looking like it compared a request, and
 * a generated `copy` would invite exactly the reuse the single-use contract forbids.
 */
class HostRequest(
    /**
     * The HTTP method in upper case: `GET`, `POST`, `PUT` or `DELETE` for the four
     * operations this pilot serves -- respectively the `:get "/"`, `:post "/:model/:id"`,
     * `:delete "/:model/:id"` and `:put "/ordering"` endpoints at lines 37, 48, 64 and 80 of
     * the retained `bookmarks` API namespace.
     *
     * Normalising the case is the construction site's job, so a consumer may compare against
     * an upper-case literal directly and needs no `uppercase()` call of its own.
     *
     * Any other method value is passed through unchanged rather than rejected at the seam.
     * Whether an unsupported method under the prefix is a 404, a 405 or something else is
     * the module's answer to give, and the request layer deliberately declines to pre-empt
     * it -- which is also why the scope guard only applies to a matched operation.
     */
    val method: String,
    /**
     * The request path, ALREADY RELATIVE to the route prefix the module is mounted at.
     *
     * The host's route map dispatches on the first path segment and rewrites the remainder
     * before it calls the mounted handler: `split-path` returns `[prefix rest]`, or
     * `[path "/"]` when the path has no second slash, and the dispatching handler then
     * associates that remainder onto the request as its path info
     * (`src/metabase/api/util/handlers.clj:12-25`). For a module mounted at `/bookmark` the
     * values that arrive here are therefore:
     *
     * | Request                      | `pathInfo`    |
     * |------------------------------|---------------|
     * | `GET /api/bookmark`          | `"/"`         |
     * | `POST /api/bookmark/card/42` | `"/card/42"`  |
     * | `PUT /api/bookmark/ordering` | `"/ordering"` |
     *
     * Handler mappings MUST be written against that relative form -- `"/"`,
     * `"/{model}/{id}"`, `"/ordering"` -- and never against the absolute `/api/bookmark/...`
     * form. This is the expensive mistake because it does not fail loudly: nothing throws,
     * no mapping reports itself unused, and every endpoint simply stops matching and answers
     * 404 (AAP 0.7.4).
     *
     * Always non-null, always begins with `/`, and never empty: the rewrite above substitutes
     * `"/"` where there is no remainder, so a bare prefix arrives as `"/"` rather than as
     * `""`.
     */
    val pathInfo: String,
    /**
     * The raw, still-encoded query string, or `null` when the request carried none.
     *
     * `null` and `""` are distinct, and both are legal. `null` means the URL had no `?` at
     * all; `""` means it had one with nothing after it. The seam does not collapse the two,
     * so a consumer that only cares whether any parameters are present must test for
     * null-or-empty explicitly.
     *
     * No decoding, splitting or parameter merging happens here. Percent-decoding and
     * parameter parsing stay with the module, so that its own web framework applies to this
     * request exactly the rules it applies to every other request it handles.
     */
    val queryString: String?,
    /**
     * Every request header, as header name to the complete list of values sent under it.
     *
     * KEYS ARE LOWER CASE. That is the host's own convention and it is carried through
     * unchanged rather than re-cased at the seam, so look-ups are ordinary case-sensitive map
     * look-ups against a lower-case literal: `headers["content-type"]` finds a header the
     * client sent as `Content-Type`, while `headers["Content-Type"]` finds nothing. There is
     * deliberately no case-insensitive lookup helper on this type -- a ninth member would
     * break the frozen signature the seam check enforces -- so a module wanting
     * case-insensitive access wraps this map on its own side of the seam.
     *
     * A header absent from the request is absent from the map rather than mapped to an empty
     * list. A single-valued header is a one-element list rather than a bare string, so no
     * consumer needs a type test, and each list keeps the order in which its values were
     * received -- which matters for the headers whose semantics are order-dependent.
     *
     * The map and its lists are effectively immutable. The module MUST NOT mutate either, and
     * MUST NOT retain them beyond the `handle` call: nothing here copies defensively, so a
     * retained reference outlives the request it describes.
     */
    val headers: Map<String, List<String>>,
    /**
     * The raw request entity stream, positioned at the first unread byte.
     *
     * READ AT MOST ONCE. This is the host's own stream, handed over as it stands: the seam
     * does not buffer it, does not copy it, does not support `reset()`, and makes no promise
     * that `markSupported()` is true. A second read sees end of stream rather than the body
     * again, so a module needing the bytes twice buffers them itself, on its own side.
     *
     * Never `null`. A request that carries no entity -- the bodiless `GET` and `DELETE`
     * operations, and any request sent with an empty body -- arrives as a stream that
     * immediately reports end of stream. Representing "no body" that way rather than as
     * `null` is what lets a module read unconditionally and get an empty result, which in
     * turn is what makes the 204-returning `PUT /ordering` and `DELETE` paths behave
     * predictably instead of needing a null check on every route.
     *
     * Closing it is the host's business. The stream's lifetime is the lifetime of the
     * underlying host request, which outlives the module's `handle` call, so a module that
     * closes it risks breaking the host's own handling of the same request.
     */
    val body: InputStream
)
