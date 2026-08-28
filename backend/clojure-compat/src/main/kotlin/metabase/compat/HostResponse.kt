package metabase.compat

/**
 * The Java-neutral HTTP response a ported Kotlin module hands back across the interop seam.
 *
 * `HostResponse` is the outbound half of the SPI pair whose inbound half is [HostRequest]: it is the value
 * returned by [ModuleHandler.handle], and it is the last thing the ported module owns. `RingTypes` — in this
 * package, and nowhere else — converts it into the Clojure Ring response map `{:status ... :headers ... :body ...}`
 * and passes that map to the Ring `respond` function. Compat alone invokes `respond` and `raise`, which is what
 * keeps the seam rule mechanically true: no Clojure value ever reaches a ported module, so a ported module cannot
 * hold one (see the Ring three-arity handler contract at `src/metabase/api/util/handlers.clj:18-25`).
 *
 * Because the module is the producer and compat is the consumer, this type carries no behaviour at all: it is
 * three values, and every question about them is answered by contract rather than by code. Those contracts are
 * load-bearing rather than cosmetic — the differential parity suite compares the status code, the response headers
 * over a named allow-list, and the parsed body's complete top-level key set and JSON value types, and every one of
 * those observations is made on what travels through here. A response that is *almost* right is a broken public
 * REST contract for `/api/bookmark`, which is the one thing this pilot must not do.
 *
 * A `null` `HostResponse` is not one of these. [ModuleHandler.handle] is declared to return `HostResponse?`, and the
 * absence of an instance means something no instance can express: the module declines the request and the host's own
 * routing continues past it, which `RingTypes` performs as `(respond nil)` — the same fall-through the retained
 * `defendpoint` router produces for a path or method it does not match (`src/metabase/api/macros.clj:767-775`). Do
 * not confuse it with the `204` below. `HostResponse(status = 204, body = null)` is a response with no entity, and
 * the client receives a `204`; a `null` return is no response at all, and the client receives whatever the next
 * handler in the host's chain produces — for `/api/bookmark` that is the host's terminal
 * `{:status 404, :body (deferred-tru "API endpoint does not exist.")}`
 * (`src/metabase/api_routes/routes.clj:150-153`), localized by the host rather than composed here.
 *
 * Ownership and mutability. An instance is treated as immutable from the moment it is returned. [headers] is a
 * read-only map and [body] is handed on to Ring by reference rather than copied, so a module that writes into the
 * array after returning it mutates a response that is already being serialized — an unsynchronized write observable
 * by the client. Returning a response transfers ownership of the array to compat; the module must not retain it.
 * The array is deliberately not defensively copied: a response body is written once and read once, and copying
 * every one of them would double the allocation on the request path for no contract that anybody needs.
 *
 * This is a plain class and deliberately not a `data class`. Structural equality over a [ByteArray] compares
 * references, so a generated `equals`/`hashCode` would look like value equality while behaving like identity — a
 * silent trap for any test that compared two responses. Identity semantics are what this type has, and stating them
 * by omitting `data` is more honest than documenting an exception to them.
 *
 * Construction sites live in the ported module (`backend/bookmarks`), which builds one per dispatch from its servlet
 * response adapter. This class therefore offers no factory, no defaults and no convenience constant: it is one of
 * the eight frozen SPI types of the `metabase.compat` allow-list, and every member of it is part of an interface a
 * separate module compiles against.
 */
class HostResponse(
    /**
     * The HTTP status code the ported endpoint produced, carried verbatim into the Ring response's `:status`.
     *
     * Compat neither validates nor rewrites it: the status a module reports is the status the client receives, and
     * the module is the authority on it. The codes the pilot has to reproduce, read off the retained implementation:
     *
     * - `200` — `GET /api/bookmark` (the normalized bookmark list, `src/metabase/bookmarks/api.clj:37-42`) and
     *   `POST /api/bookmark/{model}/{id}` (the raw inserted row, `:48-58`).
     * - `204` — `DELETE /api/bookmark/{model}/{id}` (`:64-74`) and `PUT /api/bookmark/ordering` (`:80-87`), both of
     *   which return `metabase.api.common/generic-204-no-content`. See [body] for the obligation that pairs with it.
     * - `400` — a request-validation failure (an unknown `model` or a non-positive `id`, `:50-52`), a duplicate
     *   bookmark (`[400 "Bookmark already exists"]`, `:55-57`), and a rejected collection content validation.
     * - `403` and `404` — from the permission boundary. The two are distinguished, not merged: `api/read-check`
     *   runs its existence check before its permission check (`src/metabase/api/common.clj:333-353`), so a request
     *   for a target that does not exist is a `404` and only an existing-but-forbidden target is a `403`.
     *
     * `401` is deliberately absent from that list. An unauthenticated caller is answered by the retained `+auth`
     * wrapper before the module is ever reached (`src/metabase/api/routes/common.clj:87-93,109-111`), so no
     * unauthenticated response is ever expressed as a `HostResponse`.
     */
    val status: Int,
    /**
     * The response headers, as a multi-valued map from header name to every value for that name, in the order in
     * which they are to be written.
     *
     * Key convention, stated because both ends of the seam depend on it: names are **lower-cased ASCII** —
     * `content-type`, not `Content-Type` — matching [HostRequest] and Ring's own convention. HTTP field names are
     * case-insensitive, so the casing is not observable on the wire; fixing it lower-case is what lets compat and a
     * module look a header up, compare header sets and merge them without guessing at capitalization first.
     *
     * A single-valued header is a one-element list. A header that is not set is an absent key, never a key mapped to
     * an empty list. An empty map is entirely legal and is the normal shape for a `204`.
     *
     * Carry what the module genuinely set, and nothing else. Transport headers belong to the surrounding stack:
     * `Date`, `Content-Length` and `Server` are written by the container, and session cookies by the session
     * middleware. Synthesizing any of them here would either duplicate a value the retained stack computes
     * differently or paper over one that is missing. The parity comparison is made over a named allow-list —
     * `Content-Type` plus any `Cache-Control` or `X-` prefixed header the retained stack sets, with `Date`,
     * `Content-Length`, `Server` and session cookies excluded — so an invented header is at best untested and at
     * worst a difference reported against the port.
     */
    val headers: Map<String, List<String>>,
    /**
     * The response entity as already-encoded bytes, or `null` when there is no entity at all.
     *
     * `null` versus an empty array is part of the REST contract and not a matter of style. `null` means "no body":
     * `metabase.api.common/generic-204-no-content` is `{:status 204, :body nil}`
     * (`src/metabase/api/common.clj:310-312`), and it is what both `DELETE /api/bookmark/{model}/{id}`
     * (`src/metabase/bookmarks/api.clj:74`) and `PUT /api/bookmark/ordering` (`:87`) return. An empty `ByteArray` is
     * a different thing — a zero-length entity — and is not interchangeable with `null`. A module answering `204`
     * must therefore pass `null`, which `RingTypes` maps to a Ring `:body` of `nil`; passing `ByteArray(0)` would
     * put an empty-but-present body on the wire and fail the `204` parity assertions.
     *
     * The bytes are already encoded and compat does not decode, re-encode or otherwise transform them. For the JSON
     * this pilot serves that encoding is UTF-8; where the encoding matters to a client, it is the module's job to
     * say so in the `content-type` header, because nothing downstream of here infers a charset.
     *
     * The array is not copied on construction or on read — see the class-level note on ownership. Treat it as
     * handed over: do not write to it, and do not keep a reference to it, once the response has been returned.
     */
    val body: ByteArray?
)
