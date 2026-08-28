/*
 * metabase.compat.RingTypes
 *
 * The seam itself: the ONE place a host Ring map is read or built, and the ONE place the Ring
 * `respond` and `raise` continuations are invoked.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * Four conversions and one dispatch, and nothing else:
 *
 *   Ring request map      -> HostRequest      (Phase 1 below)
 *   HostResponse          -> Ring response map (Phase 2)
 *   the two together      -> one synchronous dispatch that calls `respond` exactly once (Phase 3)
 *   a module's OpenAPI Map -> the Clojure data the host's documentation wrapper expects (Phase 4)
 *
 * plus the map READS and the one map BUILD that `RingEntryPoint`'s route error boundary needs --
 * [RingTypes.requestUri] and [RingTypes.responseStatus] in Phase 1 and 2, and
 * [RingTypes.sanitizedErrorResponse] in Phase 2. They live here for the same reason `ScopeGuard`'s
 * [RingTypes.requestMethod] and [RingTypes.requestPathInfo] do: reading or building a Ring map is
 * this file's monopoly, and a boundary that looked the keys up itself would be a second place to
 * audit.
 *
 * WHY THE EXCLUSIVITY MATTERS
 * -------------------------------------------------------------------------------------
 * AAP 0.4.5 assigns this file a monopoly, and the monopoly is what makes AAP 0.2.4's seam rule
 * MECHANICALLY true rather than merely promised: "No Clojure value crosses the seam ... The module
 * never holds a `clojure.lang` value, which is what makes the previous rule mechanically checkable."
 * A ported module receives a [HostRequest] built here -- five plain JDK values -- and returns a
 * [HostResponse] of three plain JDK values. It is handed no map it could look a Var up in and no
 * continuation it could invoke, so the claim that it cannot reach `permissions`, `session`, `users`
 * or the app-db core behind the facade's back is a property of the type system rather than of
 * anybody's discipline (AAP 0.9.2).
 *
 * Two consequences for whoever edits this package next:
 *
 *   1. `respond` and `raise` are invoked HERE and nowhere else in `backend/`. `ScopeGuard` does not
 *      break that rule by re-applying the host's own `ensure-scopes-checked` middleware: that
 *      middleware is retained Clojure and calls `respond` itself with its own 403 body
 *      (`src/metabase/api/macros/scope.clj:76-82`), so the guard PASSES the two continuations on as
 *      arguments -- exactly as the retained authentication wrapper does -- rather than invoking
 *      them. Passing them along is not invoking them, and the audit `grep` for invocation sites
 *      finds only this file.
 *   2. Reading a Ring map is likewise confined here. `ScopeGuard` needs the request's method and
 *      path in order to match an operation, so [requestMethod] and [requestPathInfo] exist for it;
 *      it does not, and must not, look the keys up itself.
 *
 * THE CLOJURE-NAMING PERMISSION, AND ITS LIMITS
 * -------------------------------------------------------------------------------------
 * This is one of exactly five sources in this module permitted to NAME a Clojure type -- with
 * `ClojureRuntime.kt`, `BoundaryFacadeImpl.kt`, `RingEntryPoint.kt` and `ScopeGuard.kt`
 * (AAP 0.4.1). It uses that permission for the stable interop surface only: `IFn` to invoke the
 * continuations and the host's JSON encoder, `IPersistentMap` and `IPersistentVector` as the shapes
 * Ring middleware expects, `Keyword` to read one that arrives in a request map, and `RT` to build a
 * map or a vector. No Var is resolved by this file itself: the two functions it invokes by name --
 * the host's JSON encoder, and on a module-reported 4xx the host's own security-header builder --
 * are resolved through [ClojureRuntime], as keywords are interned through it, so there is no second,
 * parallel lookup path to audit -- and `respond` and `raise` are not resolved at all, being handed
 * in as arguments.
 *
 * Nothing outside `clojure.lang`, the JDK and the Kotlin standard library appears, because nothing
 * else is on this module's compile classpath: no Spring, no servlet API, no persistence library and
 * no JSON library (`backend/clojure-compat/build.gradle.kts`). That last absence is why the one
 * conversion below that needs JSON -- re-encoding a request body the host's middleware has already
 * decoded -- borrows the host's own encoder instead of adding a dependency: the host's encoder is
 * also, and more importantly, the only encoder guaranteed to agree with the host's decoder. There is
 * no logger either -- this module deliberately declares no SLF4J dependency -- which is why every
 * failure below is raised as an exception carrying its own diagnosis instead of being logged and
 * swallowed.
 *
 * NO CLASS-INITIALIZATION SIDE EFFECTS
 * -------------------------------------------------------------------------------------
 * Loading this object resolves no Var, interns no keyword and touches no Clojure class: every
 * Clojure name lives in a function body, and the interned keywords below are `Lazy<Any>` whose
 * lambda descriptors name no Clojure type. That is the same discipline [ClojureRuntime] documents
 * and it exists for the same reason: `src/metabase/api_routes/routes.clj:182` names this package on
 * BOTH arms of the `-Dmb.bookmarks.impl=clojure` rollback switch, so a static initializer that
 * loaded a Metabase namespace would open a connection pool in a build step that has no database,
 * and one that threw would break the path that exists to recover from a failure of this port.
 */

package metabase.compat

import clojure.lang.IFn
import clojure.lang.IPersistentMap
import clojure.lang.IPersistentVector
import clojure.lang.Keyword
import clojure.lang.RT
import clojure.lang.Var
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Conversion between the host's Ring representation and the Java-neutral module SPI.
 *
 * ## Phase 1 -- Ring request to [HostRequest]
 *
 * The five keys the SPI needs are read out of the request map and converted to plain JDK values:
 * `:request-method` (a lower-case keyword) becomes an upper-case [String], `:path-info` falling
 * back to `:uri` becomes the path, `:query-string` becomes a nullable [String] with the null-versus-
 * empty distinction intact, `:headers` becomes a lower-case-keyed `Map<String, List<String>>`, and
 * `:body` becomes a non-null [InputStream] -- re-encoded first, when the host's JSON middleware has
 * already turned it into Clojure data, which on a real request it has. Nothing that reaches a
 * [HostRequest] is a `clojure.lang` instance; [toHostRequest] is where that is enforced, one field
 * at a time.
 *
 * ## Phase 2 -- [HostResponse] to a Ring response map
 *
 * Exactly `{:status ... :headers ... :body ...}`, with the body handed over as an [InputStream] over
 * the module's own bytes -- or `nil` where the module set none. See [toRingResponse] for the three
 * decisions that carry the most weight: why the body must not be a Clojure collection, why it must be
 * a stream rather than a `byte[]` if the host's gzip middleware is to see it at all, and why header
 * names are re-cased on the way out.
 *
 * ## Phase 3 -- dispatch
 *
 * [dispatch] converts, calls the module, converts back and invokes `respond` once, synchronously,
 * on the calling thread. An escaping exception goes to `raise`.
 *
 * ## Phase 4 -- OpenAPI
 *
 * [toRingOpenApiSpec] converts a module's plain-data description into the Clojure structure the
 * host's documentation protocol validates. The conversion is POSITION-AWARE, and it has to be: a
 * blanket keywordize fails the host's schema, and a blanket pass-through throws. The rules, with
 * their sources, are on that function.
 *
 * ## Calling convention
 *
 * These are instance members of a Kotlin `object`, so the callers inside this module -- and only
 * inside this module -- reach them as `RingTypes.foo(...)`. No `@JvmStatic` is added, deliberately:
 * nothing in retained Clojure calls this type, so there is no Java-visible static ABI to keep
 * (that obligation belongs to `RingEntryPoint`'s handler factory, which the route map names
 * directly). A test driving these from Clojure therefore goes through the singleton --
 * `(.toRingResponse RingTypes/INSTANCE response)` -- rather than through a static call.
 */
// Four conversions, each with the position-aware helpers it needs, add up to more members than
// Detekt's per-object threshold allows. Splitting them is not available and would not be right if it
// were: the whole point of this type is that reading ONE file tells you everything that crosses the
// seam, and AAP 0.4.1 fixes this module at exactly fifteen sources, so a second conversion file
// would be a sixteenth. The threshold is acknowledged and declined here rather than silently
// tripped.
@Suppress("TooManyFunctions")
public object RingTypes {

    // =============================================================================================
    // Interned keys
    //
    // One keyword per Ring key this file reads or writes, interned on first use and reused
    // thereafter. `Lazy<Any>` rather than `Lazy<Keyword>` on purpose: `Any` keeps every Clojure type
    // out of this object's static initializer, for the reason the file header records.
    // =============================================================================================

    /** `:request-method` -- read in Phase 1. */
    private val requestMethodKeyword: Lazy<Any> = lazy { keyword(KEY_REQUEST_METHOD) }

    /** `:path-info` -- read in Phase 1, and preferred over `:uri`. */
    private val pathInfoKeyword: Lazy<Any> = lazy { keyword(KEY_PATH_INFO) }

    /** `:uri` -- the fallback when a request carries no `:path-info`. */
    private val uriKeyword: Lazy<Any> = lazy { keyword(KEY_URI) }

    /** `:query-string` -- read in Phase 1. */
    private val queryStringKeyword: Lazy<Any> = lazy { keyword(KEY_QUERY_STRING) }

    /** `:headers` -- read in Phase 1 and written in Phase 2. */
    private val headersKeyword: Lazy<Any> = lazy { keyword(KEY_HEADERS) }

    /** `:body` -- read in Phase 1 and written in Phase 2. */
    private val bodyKeyword: Lazy<Any> = lazy { keyword(KEY_BODY) }

    /** `:status` -- written in Phase 2, and read there by [responseStatus]. */
    private val statusKeyword: Lazy<Any> = lazy { keyword(KEY_STATUS) }

    /** `:message` -- the one human-readable key of the sanitized error body of Phase 2. */
    private val messageKeyword: Lazy<Any> = lazy { keyword(KEY_MESSAGE) }

    /** `:error_id` -- the correlation key of the sanitized error body of Phase 2. */
    private val errorIdKeyword: Lazy<Any> = lazy { keyword(KEY_ERROR_ID) }

    /**
     * The host's JSON encoder, resolved on first use -- the one Var this file names.
     *
     * `Lazy<Any>` for the same reason as the keywords above: the field's own type names no Clojure
     * class, and the lambda's descriptor names none either, so this object still initializes on a
     * classpath without Clojure. The value is cast to `IFn` where it is invoked, inside
     * [reEncodedBody], which is a function body rather than a static initializer.
     *
     * Memoized twice over and harmlessly: [ClojureRuntime.fn] caches the Var handle, and this
     * `Lazy` avoids even the cache lookup on the hot path. It is a handle, never a value, so nothing
     * about a request is retained between requests.
     */
    private val jsonEncodeFn: Lazy<Any> = lazy { ClojureRuntime.fn(JSON_NAMESPACE, JSON_ENCODE_VAR) }

    /**
     * The host's security-header builder, resolved on first use -- the second Var this file names.
     *
     * Invoked with NO arguments, on a module-reported 4xx only, by [hostErrorHeaders]; the whole of
     * the reasoning is on [toRingResponse], under the client-error section. Held as `Lazy<Any>` for
     * the same seam reason as [jsonEncodeFn]: the field's own type and the lambda's descriptor name
     * no Clojure class, so this object still initializes on a classpath without Clojure, and the
     * value is cast to `IFn` inside a function body.
     *
     * ## This deliberately adds one name to the production allow-list
     *
     * AAP 0.5.2 enumerates the retained vars shipped code may reach, and
     * `metabase.server.middleware.security/security-headers` was not among them. It is added here
     * rather than avoided, for the reason that list exists: the alternative is to write the host's
     * Content-Security-Policy, cache and frame policy into Kotlin, which would replicate a decision
     * the AAP's own transformation rules say to delegate ("Delegate decisions, never replicate
     * them", AAP 0.2.4) and would drift the moment the host's policy changed. Delegating to the
     * host's own builder is a one-name addition that cannot drift, and the var is public, is called
     * for exactly this purpose by `src/metabase/server/middleware/exceptions.clj:59`, and is
     * invoked here with the same arity the retained call site uses.
     */
    private val securityHeadersFn: Lazy<Any> =
        lazy { ClojureRuntime.fn(SECURITY_NAMESPACE, SECURITY_HEADERS_VAR) }

    // =============================================================================================
    // Phase 1 -- Ring request to HostRequest
    // =============================================================================================

    /**
     * Converts a host Ring request map into the Java-neutral [HostRequest] a module receives.
     *
     * This is the only construction site of a [HostRequest] in the whole port, and the only place
     * the five values below are read. Every one of them is converted to a plain JDK value as it is
     * read -- a [Keyword] becomes a [String], a Clojure vector of header values becomes a
     * `List<String>` -- so no `clojure.lang` instance can reach the module. That neutrality is the
     * file's whole purpose: the root build's bytecode reference check fails a ported module's build
     * on any `clojure.*` reference, so a module could not name the type of a Clojure value even if
     * one were handed to it, and a value that arrived anyway would be an untyped `Object` nobody
     * could use. Converting here is what makes the gate an invariant rather than an obstacle.
     *
     * ### `pathInfo` is passed through UNCHANGED
     *
     * Not stripped, not re-prefixed, not normalised. The host's route map has already rewritten it:
     * `split-path` returns `[prefix rest]` -- or `[path "/"]` when the path has no second slash --
     * and `-route-map-handler` associates that remainder onto the request BEFORE calling the mounted
     * handler (`src/metabase/api/util/handlers.clj:12-25`). So the values arriving here are already
     * `"/"`, `"/card/42"` and `"/ordering"`, and a module's handler mappings are written against
     * that relative form. Re-deriving the value here would produce a 404 on every endpoint while
     * throwing nothing and reporting nothing (AAP 0.7.4).
     *
     * @param ringRequest the host's request map: a Clojure map, keyed by keyword.
     * @return the request as the module sees it.
     * @throws IllegalArgumentException if [ringRequest] is not a map, or if one of the five values
     *   is of a type a Ring request cannot legally carry. Both are faults in the caller rather than
     *   in a client request, and both surface through `raise` when they happen during [dispatch].
     */
    public fun toHostRequest(ringRequest: Any?): HostRequest {
        // The four reads happen in the order they always did -- method, path, query string, headers --
        // so a request map with more than one fault still reports the same one first. The headers are
        // then HANDED to [requestBody] rather than read again: the entity's treatment depends on the
        // request's media type (see [requestBody]), and [requestHeaders] is this file's only header
        // accessor, so reading the map a second time there would be a second normalisation to keep in
        // step with the first.
        val method = requestMethod(ringRequest)
        val pathInfo = requestPathInfo(ringRequest)
        val queryString = requestQueryString(ringRequest)
        val headers = requestHeaders(ringRequest)
        return HostRequest(
            method = method,
            pathInfo = pathInfo,
            queryString = queryString,
            headers = headers,
            body = requestBody(ringRequest, headers),
        )
    }

    /**
     * The request's HTTP method, upper-cased -- `GET`, `POST`, `PUT`, `DELETE`.
     *
     * Ring carries `:request-method` as a LOWER-CASE keyword, and [HostRequest.method] declares the
     * upper-case string form, so the case is normalised exactly once, here, and no consumer needs an
     * `uppercase()` call of its own. Upper-casing is locale-independent (Kotlin's [String.uppercase]
     * uses the root locale), which matters because the host JVM's default locale is configuration a
     * customer controls and `"i".uppercase()` is not `"I"` in every locale.
     *
     * Exposed separately from [toHostRequest] so that `ScopeGuard` can match an operation without
     * reading the request map itself -- see the file header on why that monopoly is kept.
     *
     * @throws IllegalArgumentException if the map carries no usable `:request-method`. A request map
     *   without one is not a Ring request; the Jetty adapter always supplies it.
     */
    public fun requestMethod(ringRequest: Any?): String {
        val raw = ringValue(ringRequest, requestMethodKeyword.value)
        val method = textOf(raw)
            ?: throw IllegalArgumentException(
                "The Ring request carries no usable :request-method (found ${describe(raw)}). Ring " +
                    "supplies it as a lower-case keyword such as :get, and every request that reaches a " +
                    "mounted handler has one.",
            )
        return method.uppercase()
    }

    /**
     * The request path, already relative to the module's mount point.
     *
     * Mirrors the retained accessor exactly -- `((some-fn :path-info :uri) request)`
     * (`src/metabase/api/util/handlers.clj:20`) -- including Clojure's notion of truth: `:path-info`
     * is used when it is present and not `false`, and `:uri` only otherwise. An EMPTY `:path-info`
     * is therefore used rather than falling through, because `""` is logically true in Clojure.
     *
     * Nothing is normalised, and that is deliberate even though [HostRequest.pathInfo] documents a
     * non-empty, slash-prefixed value. The route map's rewrite is what guarantees that form in
     * production; manufacturing the guarantee here would make a hand-composed request behave
     * DIFFERENTLY from the retained handler under the same input, and the differential parity suite
     * composes handlers by hand (AAP 0.10.2). Fidelity beats tidiness at this seam.
     *
     * Exposed for `ScopeGuard`'s operation matching, for the reason [requestMethod] records.
     *
     * @throws IllegalArgumentException if neither key holds a string. `:uri` is mandatory in the
     *   Ring specification, so this cannot arise from a served request.
     */
    public fun requestPathInfo(ringRequest: Any?): String {
        val pathInfo = ringValue(ringRequest, pathInfoKeyword.value)
        val path = if (isTruthy(pathInfo)) pathInfo else ringValue(ringRequest, uriKeyword.value)
        return path as? String
            ?: throw IllegalArgumentException(
                "The Ring request carries neither a :path-info nor a :uri string (found " +
                    "${describe(path)}). The route map rewrites :path-info to the path remainder before " +
                    "calling a mounted handler, and :uri is mandatory in the Ring specification.",
            )
    }

    /**
     * The request's absolute `:uri`, or `null` when the map carries none.
     *
     * The COMPANION of [requestPathInfo] rather than a duplicate of it. `requestPathInfo` mirrors
     * the retained accessor `((some-fn :path-info :uri) request)`
     * (`src/metabase/api/util/handlers.clj:20`) and therefore answers the PREFIX-RELATIVE path once
     * the route map has rewritten `:path-info` -- `"/card/42"`. This answers the path the client
     * actually asked for -- `"/api/bookmark/card/42"` -- which is the only form that correlates with
     * the retained request log, whose line is `GET /api/bookmark 500 16ms ...`
     * (`src/metabase/server/middleware/log.clj`). A diagnostic that named only the relative path
     * would be unmatchable against it.
     *
     * Exposed for the same reason [requestMethod] and [requestPathInfo] are: reading a Ring map is
     * this file's monopoly (see the file header), so [RingEntryPoint]'s error boundary asks for the
     * value instead of looking the key up itself.
     *
     * Returns `null` rather than throwing, and that is deliberate: its only caller is building a
     * diagnostic for a request that has ALREADY failed, and a reader that threw there would replace
     * the failure being reported with one of its own. `:uri` is mandatory in the Ring specification,
     * so on any served request this is a `String`; a hand-built map in a test may legitimately omit
     * it, and a non-string value is reported as absent rather than coerced.
     *
     * @param ringRequest the host's request map, or any value at all -- a non-map yields `null`.
     * @return the absolute request URI, or `null` when the map carries no `:uri` string.
     */
    public fun requestUri(ringRequest: Any?): String? = readRingValue(ringRequest, uriKeyword.value) as? String

    /**
     * The raw, still-encoded query string, or `null` when the request carried none.
     *
     * The null-versus-empty distinction is preserved rather than collapsed: `null` means the URL had
     * no `?` at all and `""` means it had one with nothing after it, and [HostRequest.queryString]
     * commits to both being legal and distinct. No decoding, splitting or parameter merging happens
     * here -- the module's own web framework applies its ordinary rules to this request.
     */
    private fun requestQueryString(ringRequest: Any?): String? =
        when (val raw = ringValue(ringRequest, queryStringKeyword.value)) {
            null -> null
            is String -> raw
            else -> throw IllegalArgumentException(
                "The Ring request's :query-string is ${describe(raw)}; Ring carries a string or nil.",
            )
        }

    /**
     * Every request header, as lower-case name to the complete list of values sent under it.
     *
     * Three conversions, each matching a contract [HostRequest.headers] states:
     *
     *  - **Keys are lower-cased.** Ring already lower-cases them, so this normally changes nothing;
     *    doing it anyway makes the SPI's case convention unconditional rather than inherited, which
     *    is what lets a module look a header up against a lower-case literal without a case-
     *    insensitive helper. Two source keys that differ only in case merge into one entry, with
     *    their values concatenated in encounter order.
     *  - **A single value becomes a one-element list**, so no consumer needs a type test, and a
     *    collection value (a Clojure vector or seq) is flattened into a list of strings in order.
     *    Order is preserved because some header semantics depend on it.
     *  - **An absent or empty value is an absent key**, never a key mapped to an empty list.
     *
     * The returned map is a snapshot: the module may read it freely and must not mutate it.
     */
    private fun requestHeaders(ringRequest: Any?): Map<String, List<String>> {
        val raw = ringValue(ringRequest, headersKeyword.value) ?: return emptyMap()
        val collected = LinkedHashMap<String, MutableList<String>>()
        for ((rawName, rawValue) in mapEntriesOf(raw, CONTEXT_REQUEST_HEADERS)) {
            val name = textOf(rawName)
                ?: throw IllegalArgumentException(
                    "A Ring request header name is ${describe(rawName)}; Ring keys the header map by " +
                        "lower-case strings.",
                )
            val values = headerValuesOf(rawValue)
            // A nameless header, and one with no values, are both "not present" rather than present
            // and empty -- so neither reaches the map at all.
            if (name.isNotEmpty() && values.isNotEmpty()) {
                collected.getOrPut(name.lowercase()) { ArrayList(values.size) }.addAll(values)
            }
        }
        return collected.mapValues { (_, values) -> values.toList() }
    }

    /**
     * The request entity stream, never `null`.
     *
     * A request that carries no entity -- the bodiless `GET` and `DELETE` operations, and any
     * request sent with an empty body -- becomes a stream that immediately reports end of stream,
     * which is the representation [HostRequest.body] commits to and what lets a module read
     * unconditionally instead of null-checking on every route. The host's own stream is handed over
     * as it stands: not buffered, not copied, readable once, and closed by the host.
     *
     * A `byte[]` body is accepted as well as an [InputStream], because a request map built by hand
     * carries one: `ring.mock.request` and the differential parity harness both compose requests
     * without a servlet container (AAP 0.10.2). It is the raw entity, byte for byte.
     *
     * A `String` body is accepted too, and it is the one shape whose treatment is NOT decided by its
     * Kotlin type alone -- see the two sections below.
     *
     * ### The production shape is none of those: it is already-decoded Clojure data
     *
     * `#'mw.json/wrap-json-body` sits ABOVE the route map in the host's handler stack
     * (`src/metabase/server/handler.clj:90`), and on a request whose content type is JSON it
     * REPLACES `:body` with the parsed value -- `(assoc request :body (json/decode+kw rdr))`
     * (`src/metabase/server/middleware/json.clj:93-103`). So by the time a mounted handler is
     * called, the entity of a `PUT /api/bookmark/ordering` is a `clojure.lang.PersistentArrayMap`
     * with keyword keys and no stream survives anywhere: the middleware consumed it. A seam that
     * rejected that shape would reject every real request carrying a body, and -- because the
     * rejection travels through `raise` -- would answer 500 where the retained implementation
     * answers 204.
     *
     * Such a body is therefore RE-ENCODED to JSON bytes here, by the host's own encoder, and the
     * module parses them with its own mapper exactly as it would parse a stream from a container.
     * The round trip is lossless for what these endpoints carry, because it is the inverse of the
     * decode that produced the value: `decode+kw` keywordizes object keys and `encode` writes a
     * keyword back as its name (both wrap Cheshire -- `src/metabase/util/json.clj:64-69` for
     * `encode`), so `{:orderings [{:type "card" :item_id 1}]}` becomes
     * `{"orderings":[{"type":"card","item_id":1}]}`. It is not, however, lossless for JSON *number
     * syntax*: a fractional `1.5` decodes to a `Double` and re-encodes as `1.5`, which is why the
     * module's mapper -- not this seam -- is what rejects a fractional integer (AAP 0.10.2's
     * validation contract; the module's Jackson configuration disables float-to-int coercion for
     * exactly this reason).
     *
     * ### A `String` is ambiguous, so the media type decides -- exactly as the host decides it
     *
     * A `String` `:body` is the one value that can be either of two things, and its Kotlin type
     * cannot tell them apart: the raw text of a hand-composed entity, or a document the host's
     * middleware has already DECODED whose top level happens to be a JSON string. `parse-json-or-exc`
     * is what draws that line, and it draws it on the media type: it replaces `:body` with the
     * decoded value only when a body is present AND `(get headers "content-type")` matches
     * `^application/(.+?\+)?json`, and otherwise leaves `:body` exactly as the container supplied it
     * (`src/metabase/server/middleware/json.clj:93-103`, the condition at `:94-96`). So this seam
     * applies the SAME test to the SAME value ([carriesJsonMediaType]):
     *
     *  - **JSON media type.** The `String` can only be a decoded document -- for every media type the
     *    middleware decodes, the container's stream is gone -- so it is re-encoded like every other
     *    decoded value and the module receives `"str"`, quotes included, as the JSON string it is.
     *  - **Any other media type, or none.** The middleware decoded nothing, so on a real request
     *    `:body` is still the container's [InputStream] and this arm is unreachable; on a hand-built
     *    map it is the raw entity, and the raw bytes are forwarded. That is the affordance
     *    `ring.mock.request`-style callers rely on, and it is what keeps the refused-media-type rows
     *    of `backend/bookmarks/PARITY.md` 10.6 and the form-encoded body of 10.11 behaving as
     *    measured.
     *
     * Mirroring the middleware's own discriminator -- the same pattern, applied with the same
     * case sensitivity, to the same lower-cased header Ring hands over -- is what keeps ONE rule in
     * two places rather than two rules. `re-find` is case-sensitive, so a `content-type` the
     * middleware did not decode is one this seam does not re-encode, whatever its spelling: a client
     * writing `Application/JSON` is decoded only because the container canonicalises that
     * well-known field value before Ring builds the header map, and in that case the value this seam
     * reads is already `application/json` too.
     *
     * ### What forwarding a decoded string raw would cost, measured
     *
     * This arm forwarded every `String` raw until 2026-08-28, and QA Issue 1 is what that produced.
     * `PUT /api/bookmark/ordering` with the body `"str"` handed the module `str` -- three bytes, no
     * quotes -- which is not parseable JSON, so the module could not read the submitted value and
     * answered a `missing required key` for `orderings` where the retained implementation answers
     * `{"specific-errors":["invalid type, received: \"str\""],"errors":{}}`. The empty JSON string
     * `""` was worse than ambiguous: it arrived as ZERO bytes, indistinguishable from a request with
     * no entity at all -- which must keep that absent-key answer (PARITY.md 10.11) -- so no module
     * could have recovered the client's value from it. The information was destroyed here, before the
     * module could see it, which is why the fix is here and not there (PARITY.md 10.16).
     *
     * ### Why re-encoding is the last branch and not the first
     *
     * The two unambiguous JDK shapes above are recognised first because they are entities whatever
     * the media type. The re-encode is the catch-all instead of a test for `IPersistentMap` or
     * `IPersistentVector`, because it must cover every value the host's decoder can produce -- a map,
     * a vector, a `Long`, a `Double`, a `Boolean` -- and enumerating those here would mean
     * re-deriving Cheshire's output types in a second place and being wrong when they change. A value
     * the encoder genuinely cannot write raises with the diagnosis, so the unencodable case is
     * reported rather than silently forwarded as an empty body.
     *
     * `content-length` needs no attention on this path even though the byte count has changed: the
     * module's servlet adapter buffers the entity it is given and answers `Content-Length` from the
     * buffer rather than from the header
     * (`backend/bookmarks/src/main/kotlin/metabase/bookmarks/servlet/HostServletRequest.kt`, the
     * `CONTENT_LENGTH_KEY` handling), so the length a framework reads is the length of the bytes it
     * can actually read.
     *
     * @param ringRequest the host's request map.
     * @param headers the request's headers as [requestHeaders] normalised them -- handed in rather
     *   than re-read, so the media-type test below sees exactly the values the module will see.
     */
    private fun requestBody(ringRequest: Any?, headers: Map<String, List<String>>): InputStream =
        when (val raw = ringValue(ringRequest, bodyKeyword.value)) {
            null -> ByteArrayInputStream(EMPTY_BODY)
            is InputStream -> raw
            is ByteArray -> ByteArrayInputStream(raw)
            // A decoded document whose top level is a JSON string, or a hand-composed raw entity. The
            // media type is the only thing that tells them apart, and it is the host's own test.
            is String ->
                if (carriesJsonMediaType(headers)) {
                    ByteArrayInputStream(reEncodedBody(raw))
                } else {
                    // Decoded as UTF-8 explicitly rather than through the platform default, so the
                    // bytes a module parses do not depend on the host JVM's `file.encoding`.
                    ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8))
                }
            else -> ByteArrayInputStream(reEncodedBody(raw))
        }

    /**
     * Whether the host's JSON middleware would have DECODED this request's body.
     *
     * The host's rule, reproduced rather than approximated: `parse-json-or-exc` reads
     * `(get headers "content-type")` and keeps the body only if `re-find` finds
     * `^application/(.+?\+)?json` in it (`src/metabase/server/middleware/json.clj:93-103`). Three
     * details are deliberate, and each is a way the two could have drifted apart:
     *
     *  - **The header name is lower case.** Ring keys its header map by lower-cased names and
     *    [requestHeaders] normalises again unconditionally, so the literal here is the only spelling
     *    that can match -- the same one the middleware writes.
     *  - **The match is `containsMatchIn`, not `matches`.** `re-find` succeeds on a partial match, and
     *    the pattern is anchored at the start of the input by its own `^` rather than by the call, so
     *    `application/json; charset=utf-8` matches and `text/application/json` does not. Java's `^`
     *    without `MULTILINE` matches at input start only, which is what makes those two the same
     *    statement.
     *  - **Case sensitivity is inherited, not chosen.** `re-find` is case-sensitive and this pattern
     *    carries no `CASE_INSENSITIVE` flag, so a media type the middleware declines is one this test
     *    declines. Widening it here would re-encode a body the middleware left as a stream -- which
     *    cannot happen, since a stream never reaches the `String` arm -- or, on a hand-composed map,
     *    re-encode an entity whose caller meant it raw.
     *
     * The FIRST value is the one tested, because that is the one the middleware sees: Ring's adapters
     * carry one string per header name, joining a repeated name into that single comma-separated
     * value, and [requestHeaders] preserves it as the first element.
     *
     * @param headers the request's headers, already lower-cased and normalised.
     * @return `true` when the host would have replaced `:body` with decoded data for this request.
     */
    private fun carriesJsonMediaType(headers: Map<String, List<String>>): Boolean {
        val contentType = headers[HEADER_CONTENT_TYPE]?.firstOrNull() ?: return false
        return JSON_MEDIA_TYPE_PATTERN.containsMatchIn(contentType)
    }

    /**
     * Re-encodes an already-decoded request body to the JSON bytes a module can parse.
     *
     * Uses the host's `encode` (`metabase.util.json`), resolved through [ClojureRuntime] on first
     * use, for the two reasons the file header gives: this module has no JSON library of its own,
     * and the host's encoder is the one that agrees with the host's decoder. `encode` returns a
     * `String` (`src/metabase/util/json.clj:64-69`, which delegates to Cheshire's
     * `generate-string`), so the bytes are taken as UTF-8 explicitly -- JSON's default and required
     * encoding for a bare byte stream (RFC 8259 §8.1) -- rather than through the platform default.
     *
     * Both failure modes name the value and the encoder, because a request that cannot be re-encoded
     * is a fault at the seam and the reader needs to know which half to look at.
     *
     * @param decoded the non-null `:body` value the host's middleware installed: any value its
     *   decoder produced that is not an entity in its own right, plus the `String` whose media type
     *   proves it was decoded ([carriesJsonMediaType]).
     * @return the entity as UTF-8 JSON bytes.
     * @throws IllegalArgumentException if the host's encoder cannot write the value, or returns
     *   something other than a string. Raised rather than logged, and it reaches the client through
     *   `raise` -- the same route any other malformed-request-map fault takes.
     */
    private fun reEncodedBody(decoded: Any): ByteArray {
        val encoded: Any? = try {
            encodeWithHostEncoder(decoded)
        } catch (@Suppress("TooGenericExceptionCaught") failure: RuntimeException) {
            // Deliberately broad: Cheshire reports an unwritable value as an assortment of
            // unchecked exceptions and `ClojureRuntime.fn` reports an unresolvable var as another,
            // and all of them mean one thing to this caller -- the entity cannot be handed on.
            // `Error` is deliberately not caught.
            throw IllegalArgumentException(
                "The Ring request's :body is ${describe(decoded)}, which the host's own JSON encoder " +
                    "($QUALIFIED_JSON_ENCODE) could not write. A body in this position has already been " +
                    "decoded by the host's JSON middleware " +
                    "(`src/metabase/server/middleware/json.clj:93-103`), so it is re-encoded here for the " +
                    "module to parse; a value that will not round-trip cannot be handed on as an entity.",
                failure,
            )
        }
        return (encoded as? String)?.toByteArray(Charsets.UTF_8)
            ?: throw IllegalArgumentException(
                "$QUALIFIED_JSON_ENCODE returned ${describe(encoded)} for a :body of " +
                    "${describe(decoded)}; it is declared to return the JSON string " +
                    "(`src/metabase/util/json.clj:64-69`). The host's JSON utilities have changed shape " +
                    "and this conversion must be updated with them.",
            )
    }

    /**
     * Invokes the host's encoder on the calling thread, and -- only if that exhausts the stack --
     * once more on a thread with one deep enough for the deepest body the host can deliver.
     *
     * ## Why an encode can exhaust a request thread's stack, and why only this leg can
     *
     * Cheshire's writer recurses once per level of the value
     * (`cheshire.generate/generate`, reached through `metabase.util.json/encode`), so a legally deep
     * body costs stack in proportion to its nesting. Measured against the host's own
     * cheshire 6.2.0 and jackson 2.21.5, a body nested 999 deep needs more than 1 MiB and less than
     * 2 MiB to write with a cold, interpreted generator -- and a JVM's default thread stack is about
     * 1 MiB. A `PUT /api/bookmark/ordering` carrying an ignored field nested 999 deep therefore
     * answered a sanitized 500 from [RingEntryPoint]'s error boundary, where the retained
     * implementation answers 204 (QA P5-2).
     *
     * The divergence belongs to this seam and to nothing else. The retained handler is called with
     * the value the host's middleware already parsed and never writes it back, so it pays no such
     * cost. The module's own work at that depth is safe: its parser is iterative, and data binding
     * and `readTree` at depth 999 both succeed on a 512 KiB stack. Only the re-encode this seam adds
     * -- the price of handing a module bytes when the middleware has consumed the stream
     * ([requestBody]) -- recurses, so only this leg has a depth limit the host does not.
     *
     * ## The retry is bounded, and by the host rather than by hope
     *
     * `#'mw.json/wrap-json-body` parses the entity before the route map with the host's Jackson,
     * whose `StreamReadConstraints` default limits nesting to 1000 -- a request nested 1001 deep is
     * refused by the host and never reaches a mounted handler at all. So the recursion this method
     * protects is bounded at 1000 levels, and [DEEP_ENCODE_STACK_BYTES] is eight times the depth-999
     * measurement above. The retry is a sufficient answer to a bounded problem, not an unbounded
     * escalation, and there is no second retry: a value that overflows even that stack is reported
     * with the ORIGINAL error, so the caller sees exactly what it would have seen without this
     * method.
     *
     * ## What the helper thread does and does not change
     *
     * It is started and joined inside this call, so the request is still served synchronously by the
     * thread the host bound: nothing is queued, no work outlives the response, and AAP 0.7.3's
     * prohibition on an executor "between the Ring handler and the controller" is untouched -- the
     * module has not been entered yet and is not entered here. The thread runs one pure function of
     * one in-memory value: no I/O, no lock, no database. Three properties of the calling thread are
     * carried across regardless, because the encoder is host code and must behave as it would in
     * place:
     *
     *  - the Clojure thread-binding frame, so any `binding` in effect -- Cheshire's own
     *    `*json-factory*`, or a test's rebinding of it -- applies to the retry as well;
     *  - the context classloader, which is what the host's own code resolves resources against;
     *  - the daemon flag, set so a helper cannot delay JVM shutdown if the join is abandoned.
     *
     * The join is unbounded, deliberately: an in-line encode has no timeout either, so bounding it
     * here would introduce a failure mode that does not exist today rather than remove one. An
     * interrupt while joining restores the flag and reports the original overflow.
     *
     * @param decoded the already-parsed `:body` value to write.
     * @return whatever the host's encoder returned, unexamined -- [reEncodedBody] owns the contract
     *   that it is a `String`.
     */
    private fun encodeWithHostEncoder(decoded: Any): Any? {
        val encoder = jsonEncodeFn.value as IFn
        return try {
            encoder.invoke(decoded)
        } catch (overflow: StackOverflowError) {
            encodeOnDeepStack(encoder, decoded, overflow)
        }
    }

    /**
     * Runs `encoder` over `decoded` on a fresh [DEEP_ENCODE_STACK_BYTES] thread, synchronously.
     *
     * Separated from [encodeWithHostEncoder] so the recovery path is readable on its own and so the
     * decision table below sits next to the code that implements it. Every outcome is accounted for:
     *
     *  - the thread cannot be created (the JVM cannot reserve the stack) -> report `overflow`, the
     *    failure the caller already had;
     *  - the retry overflows too -> report `overflow`, with the retry's own error attached as
     *    suppressed so the second attempt is visible in the log;
     *  - the retry fails for any other reason -- an unwritable value, an unresolvable var -> report
     *    THAT failure, so [reEncodedBody]'s diagnosis is the one the reader sees;
     *  - the retry succeeds -> its value, which is the whole point.
     *
     * @param encoder the host's `encode`, already resolved.
     * @param decoded the value to write.
     * @param overflow the failure the in-line attempt raised, reported unchanged if the retry cannot
     *   improve on it.
     */
    private fun encodeOnDeepStack(encoder: IFn, decoded: Any, overflow: StackOverflowError): Any? {
        val callerBindings: Any? = Var.getThreadBindingFrame()
        val callerLoader: ClassLoader? = Thread.currentThread().contextClassLoader
        var encoded: Any? = null
        var failure: Throwable? = null
        val worker = Runnable {
            Var.resetThreadBindingFrame(callerBindings)
            try {
                encoded = encoder.invoke(decoded)
            } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
                // Every throwable is captured rather than allowed to kill the helper silently: this
                // thread has no other reporting channel, and an uncaught failure here would surface
                // as a null result with no explanation of why.
                failure = thrown
            }
        }
        val thread: Thread = try {
            Thread(null, worker, DEEP_ENCODE_THREAD_NAME, DEEP_ENCODE_STACK_BYTES)
        } catch (@Suppress("SwallowedException") exhausted: OutOfMemoryError) {
            // A machine that cannot reserve the stack cannot serve this request either way; the
            // caller is told what actually failed, and the allocation failure is not conflated with
            // the encode.
            overflow.addSuppressed(exhausted)
            throw overflow
        }
        thread.isDaemon = true
        thread.contextClassLoader = callerLoader
        thread.start()
        try {
            thread.join()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            overflow.addSuppressed(interrupted)
            throw overflow
        }
        when (val thrown = failure) {
            null -> return encoded
            is StackOverflowError -> {
                overflow.addSuppressed(thrown)
                throw overflow
            }
            else -> throw thrown
        }
    }

    // =============================================================================================
    // Phase 2 -- HostResponse to a Ring response map
    // =============================================================================================

    /**
     * Converts a module's [HostResponse] into the Ring response map the host's middleware expects.
     *
     * Exactly three keys -- `:status`, `:headers` and `:body` -- which is the shape every retained
     * handler produces and the shape the outer stack is written against. The status a module reports
     * is the status the client receives, no transport header is invented here (`Content-Length`,
     * `Date` and `Server` belong to the container, and session cookies to the session middleware),
     * and the module's own headers are never overwritten. On a 4xx the map is SEEDED with the
     * host's own error-response security headers before the module's are laid over it, which is the
     * one thing this conversion adds rather than converts; the section on it below is where that is
     * justified.
     *
     * ### The body is an [InputStream] over the module's bytes, and never a Clojure collection
     *
     * Two independent constraints meet on this one slot, and the body type has to satisfy both.
     *
     * *It must not be a Clojure collection.* `wrap-streamed-json-response*` re-encodes the body -- and
     * only then attaches a content type -- when, and only when, `(coll? (:body response))` holds
     * (`src/metabase/server/middleware/json.clj:62-68`). Handing it a Clojure map or vector would
     * therefore JSON-encode the module's JSON a second time, producing a quoted string where an object
     * belongs. Neither a `byte[]` nor an `InputStream` is a `coll?`, so either travels untouched.
     *
     * *It must be a body the host's gzip middleware recognises.* `wrap-gzip` is mounted in the host's
     * middleware onion (`src/metabase/server/handler.clj:110`, required at `:27`) and its predicate
     * compresses a `200` response only when the body is a `String` longer than 200 characters, a `seq?`
     * with a flushable `GZIPOutputStream`, a `java.io.InputStream` -- with **no** size threshold -- or a
     * `File` (`ring.middleware.gzip/gzip-response` in `amalloy/ring-gzip-middleware` 0.1.4). A `byte[]`
     * matches none of those four. The retained leg is compressed on every one of these responses,
     * because the collection body it returns has already become a `PipedInputStream` by the time
     * `wrap-gzip` sees it (`streamed-json-response`, `json.clj:49-60`), and an `InputStream` is exactly
     * what the predicate matches.
     *
     * So the bytes are handed over **wrapped in a [ByteArrayInputStream]**. That is the narrowest body
     * type that satisfies both constraints at once, and the divergence it removes is not cosmetic: with
     * a bare `byte[]` a 1,000-row `GET /api/bookmark` went out at 779,023 bytes against the retained
     * leg's 13,500 gzipped bytes -- 57.7x on H2 and 58.3x on PostgreSQL and MySQL, and 1,620,181 against
     * 61,963 bytes at 5,000 rows -- for identical decoded JSON. `Content-Encoding` is consequently
     * inside the header allow-list the differential suite compares, and the two legs are required to
     * agree on it.
     *
     * Three consequences worth stating rather than rediscovering:
     *
     *  - **The module owns `Content-Type`.** Because the JSON middleware does not attach one to a
     *    non-collection body, this conversion has to carry the module's header through faithfully --
     *    which is also why the casing below is chosen the way it is.
     *  - **The bytes stay byte-exact.** A `String` body would be re-encoded downstream with the charset
     *    parsed out of `Content-Type`, falling back to the JVM's default when none is declared, whereas
     *    the retained streaming writer always forces UTF-8. A [ByteArrayInputStream] keeps the module's
     *    own bytes -- `ring.core.protocols` extends its response-body protocol to `java.io.InputStream`
     *    (`ring/core/protocols.clj:69-73`), which copies them to the output stream verbatim -- so there
     *    is no round trip and no dependence on `file.encoding`. Where `wrap-gzip` does compress, it is
     *    the same transfer encoding the retained leg has always used and it computes its own
     *    `Content-Length` by dropping the header (`gzipped-response`), which is consistent with this
     *    conversion inventing no length of its own.
     *  - **The stream is read exactly once, downstream, and never by this module.** It is over an array
     *    already in memory, so it needs no thread, no buffer management and no closing here; whoever
     *    consumes the response -- the servlet writer, or `wrap-gzip`'s compressing thread -- reads it and
     *    closes it. That is the same single-consumption contract the retained `PipedInputStream` body
     *    carries, so nothing downstream is being asked for a behaviour it does not already provide.
     *
     * A `null` [HostResponse.body] becomes `:body nil`, and that is the ONE case that is not a stream.
     * It is the exact shape of `metabase.api.common/generic-204-no-content` -- `{:status 204, :body nil}`
     * (`src/metabase/api/common.clj:310-312`) -- which both `DELETE /api/bookmark/{model}/{id}` and
     * `PUT /api/bookmark/ordering` return today. An EMPTY byte array is a different thing -- a
     * zero-length entity that is present -- and becomes a zero-length [ByteArrayInputStream] rather than
     * `nil`: collapsing the two would turn a `200` with an empty body into a bodiless response.
     *
     * ### A module-reported 4xx is seeded with the host's error-response security headers
     *
     * QA P6-1. A retained handler does not RETURN its 400, 403 or 404 -- it THROWS, and
     * `mw.exceptions/api-exception-response` builds the response for it with
     * `:headers (mw.security/security-headers)`, called with NO arguments
     * (`src/metabase/server/middleware/exceptions.clj:59`). The outer security middleware then
     * merges, and the merge is deliberately response-first: `(update response :headers #(merge %2 %1
     * cors-headers) headers)` (`src/metabase/server/middleware/security.clj:566-587`) puts the
     * RESPONSE's headers over the ones it computed from the request. So on every retained 4xx it is
     * the zero-argument copy that survives -- and the zero-argument copy has no `:nonce`, so its
     * `Content-Security-Policy` carries no `'nonce-...'` token (`security.clj:249-250,279-280`).
     *
     * A module that simply returns a 4xx sets no security header at all, so the request-derived,
     * NONCE-BEARING policy survives instead, and the ported leg's error responses carried a nonce
     * where the retained leg's did not. A full header diff of both legs found that to be the only
     * divergence on those responses; every other header already matched.
     *
     * The seeding reproduces the retained mechanism rather than its output: the same var, the same
     * arity, called freshly per response, with the module's own headers laid over the result so
     * `Content-Type` -- which only the module knows -- still wins. Three consequences are worth
     * stating because they are what keeps the change from being wider than the finding:
     *
     *  - **Only 4xx.** A 2xx or a 3xx is a response the retained leg also RETURNS, so it carries no
     *    security headers of its own and the request-derived nonce-ful policy is correct on both
     *    legs -- `GET /api/bookmark`'s 200 and both 204s are measured as matching today, and seeding
     *    them would introduce the divergence this removes. A 5xx is excluded for a different
     *    reason: [RingEntryPoint]'s error boundary owns the 500 contract and answers it identically
     *    on both legs, so this conversion must not reshape it.
     *  - **A declined request is untouched,** because it never reaches this function: `handle`
     *    returning `null` is answered as `(respond nil)` and the HOST produces the terminal 404, on
     *    both legs alike ([dispatch]).
     *  - **No policy is written here.** Cache, CSP, HSTS and frame policy all come from the host's
     *    own builder, so a change to any of them reaches this path the same way it reaches the
     *    retained path. That is also why the whole map is seeded rather than the one header the diff
     *    named: taking only `Content-Security-Policy` would have been a Kotlin judgement about which
     *    of the host's error-response headers matter.
     *
     * ### Header names are canonicalised on the way out
     *
     * The SPI keys headers in lower case ([HostResponse.headers]), and Ring's own response
     * convention is the conventional HTTP casing -- Metabase writes `{"Content-Type"
     * "application/json"}` itself (`src/metabase/api/macros/scope.clj:80`). Two concrete reasons make
     * the re-casing mandatory rather than cosmetic: the JSON middleware's `contains?` test above is
     * against the exact-case string `"Content-Type"` (`:66`), and AAP 0.10.2 compares this header
     * against the retained stack's output by name.
     *
     * The policy is deliberately minimal and idempotent: split on `-`, upper-case the FIRST
     * character of each token, and leave the rest of each token exactly as given. So `content-type`
     * becomes `Content-Type`, an already-canonical `Content-Type` is unchanged, and an acronym a
     * module wrote itself -- `X-CSRF-Token` -- keeps its capitals instead of being mangled to
     * `X-Csrf-Token` by a blanket title-case. Nothing else about a header is touched.
     *
     * A single-valued header is emitted as a bare string and a multi-valued one as a Clojure vector.
     * Ring accepts either, and the bare string is what the retained code produces, so a comparison
     * of two response maps is not tripped by a one-element wrapper.
     *
     * ### The status is widened to `Long`
     *
     * A Clojure integer literal is a `Long`, so every retained handler's `:status` is one. A boxed
     * `Integer` would be equal under Clojure's `=` but not identical in type, and code that
     * dispatches on a status with `case` or tests it with `instance?` is entitled to see what it has
     * always seen. Widening costs nothing and removes the question.
     *
     * ### `:headers {}` versus no `:headers` key
     *
     * The map always carries all three keys, including an empty `:headers` where a module set none.
     * The retained 204 has no `:headers` key at all, and the two are observationally identical
     * downstream: the security middleware merges into it (`(update response :headers merge ...)`,
     * which treats `nil` and `{}` alike), the JSON middleware's `contains?` test is false either way,
     * and `assoc-in` creates the map when it is absent. A stable three-key shape is easier to reason
     * about than a conditional one, so it is preferred over saving a key.
     *
     * @param response the module's response; its byte array is wrapped by reference, not copied, so
     *   ownership of the array transfers here exactly as [HostResponse] documents.
     * @return the Ring response map, ready for the `respond` continuation.
     * @throws IllegalArgumentException if a header name is blank, if a header maps to an empty list
     *   -- the SPI says an unset header is an absent key -- or if two names collide once canonicalised.
     */
    public fun toRingResponse(response: HostResponse): IPersistentMap =
        clojureMap(
            listOf(
                statusKeyword.value to response.status.toLong(),
                headersKeyword.value to ringHeaders(response.status, response.headers),
                bodyKeyword.value to ringBody(response.body),
            ),
        )

    /**
     * The `:body` value of a Ring response map: a stream over the module's bytes, or `nil`.
     *
     * The whole of the decision is in [toRingResponse]'s documentation; this function is where it is
     * applied, and the two branches are the two cases that section distinguishes. `null` is the
     * bodiless `204`, and everything else -- INCLUDING a zero-length array -- becomes a stream, because
     * a zero-length entity that is present is not the same response as no entity at all.
     *
     * No copy is made: [ByteArrayInputStream] reads the caller's array in place, which is the ownership
     * transfer [HostResponse] already specifies.
     */
    private fun ringBody(body: ByteArray?): InputStream? = body?.let(::ByteArrayInputStream)

    /**
     * The `:headers` value of a Ring response map: canonical names, Ring-shaped values.
     *
     * Empty in, empty out for every status the host's own handlers answer by RETURNING -- an empty
     * Clojure map, never `nil`, for the reason [toRingResponse] records.
     *
     * On a client error the map is seeded from [hostErrorHeaders] first and the module's headers are
     * put over it, which is the merge direction `add-security-headers*` uses for the retained leg's
     * thrown 4xx (`src/metabase/server/middleware/security.clj:566-587`, response-first). The status
     * window is exactly `400..499`; [toRingResponse]'s client-error section is where that window,
     * and each of the statuses deliberately left out of it, is justified.
     *
     * A seeded name is dropped when the module sets the same header under a different casing, so one
     * header cannot leave here as two entries: `canonicalHeaderName` normalises the module's side,
     * but the host writes its own map's keys and the two spellings must still resolve to one.
     *
     * @param status the status the module reported, which decides whether seeding applies.
     * @param headers the module's own headers, lower-cased as the SPI keys them.
     */
    private fun ringHeaders(status: Int, headers: Map<String, List<String>>): IPersistentMap {
        val merged = LinkedHashMap<String, Any>()
        if (status in CLIENT_ERROR_MIN..CLIENT_ERROR_MAX) {
            for ((rawName, rawValue) in mapEntriesOf(hostErrorHeaders(), CONTEXT_SECURITY_HEADERS)) {
                val name = textOf(rawName)
                    ?: throw IllegalStateException(
                        "$QUALIFIED_SECURITY_HEADERS returned a map keyed by ${describe(rawName)}; a " +
                            "Ring response's header names are strings.",
                    )
                // A header the host declined to set is an absent key here, exactly as it is for a
                // module ([ringHeaderValue]) -- `security-headers` builds its map with `when-let`
                // and `merge`, so a nil never appears, and one appearing would mean the shape has
                // changed rather than that a header should be emitted with no value.
                if (name.isNotBlank() && rawValue != null) {
                    merged[name] = rawValue
                }
            }
        }
        for ((rawName, values) in headers) {
            val name = canonicalHeaderName(rawName)
            merged.keys.firstOrNull { seeded -> seeded != name && seeded.equals(name, ignoreCase = true) }
                ?.let(merged::remove)
            merged[name] = ringHeaderValue(rawName, values)
        }
        return clojureMap(merged.toList())
    }

    /**
     * The host's own error-response security headers: `(security-headers)`, no arguments.
     *
     * The same call `mw.exceptions/api-exception-response` makes when it builds a retained handler's
     * 4xx (`src/metabase/server/middleware/exceptions.clj:59`), so what comes back is the map the
     * retained leg's error responses carry -- including, and this is the point of the whole
     * exercise, a `Content-Security-Policy` with no nonce in it. Called freshly for every response
     * rather than memoized: `cache-prevention-headers` puts the current time in `Last-Modified` and
     * the policy reads settings (`src/metabase/server/middleware/security.clj:49-54,482-504`), so a
     * cached map would freeze a timestamp and a setting into every later error.
     *
     * A failure is raised with its diagnosis rather than swallowed. Falling back to "no seeding"
     * would answer with the nonce-bearing policy and silently restore the divergence, and the
     * retained leg fails on this same call in the same circumstances, so raising is both the honest
     * and the faithful behaviour. It reaches the client through `raise`, like every other fault at
     * this seam.
     *
     * @return the header map the host builds for an error response, never `null`.
     * @throws IllegalStateException if the var cannot be resolved or invoked, or answers with
     *   something that is not a map.
     */
    private fun hostErrorHeaders(): Any {
        val produced: Any? = try {
            (securityHeadersFn.value as IFn).invoke()
        } catch (@Suppress("TooGenericExceptionCaught") failure: RuntimeException) {
            // Deliberately broad, and for the same reason [reEncodedBody]'s catch is: an
            // unresolvable var, a namespace that will not load and a policy that throws while
            // reading a setting are three different unchecked exceptions that mean one thing here.
            // `Error` is deliberately not caught.
            throw IllegalStateException(
                "$QUALIFIED_SECURITY_HEADERS could not be invoked, so a module-reported client error " +
                    "cannot be given the security headers the retained implementation gives it " +
                    "(`src/metabase/server/middleware/exceptions.clj:59`). The host's security " +
                    "middleware has changed shape and this conversion must be updated with it.",
                failure,
            )
        }
        return produced
            ?: throw IllegalStateException(
                "$QUALIFIED_SECURITY_HEADERS returned nil; it is declared to return the header map " +
                    "(`src/metabase/server/middleware/security.clj:482-504`).",
            )
    }

    /**
     * `content-type` becomes `Content-Type`; see [toRingResponse] for the policy and its two reasons.
     */
    private fun canonicalHeaderName(name: String): String {
        require(name.isNotBlank()) {
            "A response header name is blank. A module must not set a header it cannot name."
        }
        return name.split(HEADER_NAME_SEPARATOR).joinToString(HEADER_NAME_SEPARATOR.toString()) { token ->
            if (token.isEmpty()) token else token[0].uppercaseChar() + token.substring(1)
        }
    }

    /** A bare string for one value, a Clojure vector for several. Ring accepts both. */
    private fun ringHeaderValue(name: String, values: List<String>): Any =
        when (values.size) {
            0 -> throw IllegalArgumentException(
                "The response header \"$name\" maps to an empty list. A header a module did not set " +
                    "must be an absent key rather than a key with no values.",
            )
            1 -> values[0]
            else -> clojureVector(values)
        }

    /**
     * The `:status` of a Ring response map, or `null` when there is none to read.
     *
     * Written for [RingEntryPoint]'s error boundary, which has to tell a 5xx a module (or the
     * retained handler behind the rollback switch) produced from every other answer WITHOUT reading
     * the map itself -- the monopoly the file header states. It answers `null` in all three
     * legitimate "no status" cases rather than distinguishing them, because the caller treats them
     * identically, passing the response through untouched:
     *
     *  - `nil`, the response a handler returns to DECLINE a request (`api.macros:773-775`), which
     *    falls through to the next handler and ultimately to the host's own 404;
     *  - a value that is not a map at all, which nothing in the retained chain produces and which
     *    this file must not start rejecting on a failure path;
     *  - a map with no `:status`, or one whose `:status` is not a number.
     *
     * The status is narrowed to [Int] from any [Number], because Clojure writes a `Long` and Kotlin
     * writes an `Int`: both shapes reach this function -- the retained handlers produce the first and
     * [toRingResponse] the second -- and a comparison against 500 must not depend on which.
     *
     * @param ringResponse a Ring response map, `nil`, or any other value.
     * @return the numeric `:status`, or `null` when the value carries none.
     */
    public fun responseStatus(ringResponse: Any?): Int? =
        (readRingValue(ringResponse, statusKeyword.value) as? Number)?.toInt()

    /**
     * The generic error response the route error boundary answers with in place of a leaking one.
     *
     * Exactly `{:status <status>, :body {:message <message>, :error_id <errorId>}}` -- two keys, and
     * a body of exactly two keys. Every decision here is a fidelity decision rather than a taste
     * one, so each is recorded:
     *
     *  - **`:message` and `:error_id`, snake_case, unnamespaced keywords.** `:message` is the key the
     *    retained `api-exception-response` uses in EVERY branch of its body
     *    (`src/metabase/server/middleware/exceptions.clj:29-62`), including the `hide-stacktraces`
     *    branch this response reproduces, so a client that reads `body.message` today reads it after
     *    this change too. `:error_id` follows Metabase's JSON surface, which is snake_case
     *    throughout (`user_id`, `item_id`, `created_at` in this module's own responses).
     *  - **No `:headers` key.** The whole response map is REPLACED rather than updated, so a
     *    `Content-Length` or a `Content-Type` computed for the leaking body cannot survive alongside
     *    a shorter one. Nothing is lost by omitting it: `add-security-headers` merges into whatever
     *    it is given and `(update nil :headers merge ...)` and `(update {} :headers merge ...)` agree,
     *    `add-content-type` labels the response, and `wrap-streamed-json-response` attaches
     *    `application/json; charset=utf-8` itself when it serializes a collection body -- which this
     *    body is, being a Clojure map (`src/metabase/server/middleware/json.clj:62-68`). That last
     *    point is why the body is built as Clojure DATA and not as bytes: it is the retained JSON
     *    middleware, not this file, that must serialize and label it, exactly as it does for the
     *    retained error bodies the differential suite compares against.
     *  - **The status is widened to `Long`,** for the reason [toRingResponse] records: a Clojure
     *    integer literal is a `Long`, and retained code is entitled to see what it has always seen.
     *
     * @param status the HTTP status to answer with -- the failure's own `:status-code` when it had
     *   one, else 500. Passed in rather than defaulted here, because choosing it is the boundary's
     *   classification decision and this function's job is only to render it.
     * @param message the client-visible text. The boundary passes the literal
     *   `"Something went wrong"`, which is what the retained `hide-stacktraces` branch produces.
     * @param errorId the correlation identifier that also appears in the protected ERROR log, so an
     *   operator can join a user's report to the one log record that carries the stack trace.
     * @return the Ring response map, ready for the `respond` continuation.
     */
    public fun sanitizedErrorResponse(status: Int, message: String, errorId: String): IPersistentMap =
        clojureMap(
            listOf(
                statusKeyword.value to status.toLong(),
                bodyKeyword.value to clojureMap(
                    listOf(
                        messageKeyword.value to message,
                        errorIdKeyword.value to errorId,
                    ),
                ),
            ),
        )

    // =============================================================================================
    // Phase 3 -- dispatch, and the only invocation of `respond` or `raise` in the whole port
    // =============================================================================================

    /**
     * Runs one request through a module and answers the host, synchronously, on the calling thread.
     *
     * The whole of the request path, in four steps and in this order:
     *
     *  1. convert the Ring request into a [HostRequest];
     *  2. call the module;
     *  3. convert the returned [HostResponse] into a Ring response map -- or, when the module
     *     returned `null`, carry that `null` through untouched;
     *  4. invoke `respond` with it -- ONCE.
     *
     * Anything that escapes steps 1 to 3 goes to `raise` instead, and `respond` is then not called
     * at all. **The ordering is the guarantee**: all three conversions complete before the single
     * `respond` call, so a conversion failure cannot arrive after the host has already been answered.
     * That is the double-continuation bug this shape exists to make impossible -- a Ring handler must
     * call exactly one of the two, exactly once, and a `respond` followed by a `raise` corrupts the
     * response the client is already receiving.
     *
     * ### A module that returns `null` is answered with `(respond nil)`, and nothing is invented
     *
     * `null` from [ModuleHandler.handle] means the module does not serve this request, and the whole
     * of the handling is to pass `nil` to `respond`. No status is synthesized -- not a 404, not a 405,
     * not a body. That is what the retained router does with the same situation
     * (`src/metabase/api/macros.clj:767-775`), and because the host composes handlers with
     * `compojure.core/routes` (`src/metabase/api/util/handlers.clj:65-71`) a `nil` response falls
     * through to the next handler and ultimately to the host's own terminal 404
     * (`src/metabase/api_routes/routes.clj:150-153`). Answering here instead would skip every handler
     * mounted between the two -- `dev.api.routes` in a development build -- and would hardcode in
     * Kotlin a body the host localizes. Step 4 still runs exactly once: fall-through is a `respond`
     * call with `nil`, never a silent return.
     *
     * If `respond` itself throws, the exception propagates to the caller rather than being handed to
     * `raise`. By then the host owns the response and a second continuation would be precisely the
     * bug above.
     *
     * ### `raise` is the fallback, not the design
     *
     * A ported module maps its own outcomes -- 400, 403, 404 and the 204s -- and RETURNS them, with
     * the bodies and headers the frozen wire format requires; [ModuleHandler.handle] states that
     * contract. An exception travelling this path produces whatever the host's outermost error
     * handling makes of it, which is not the body the differential parity suite compares against. So
     * `raise` exists for genuine faults: a broken request map, a module defect, a database failure.
     * Nothing is swallowed and no request thread dies silently, which is why the catch is broad.
     *
     * ### Synchronous, on this thread, with nothing in between
     *
     * No executor, no `CompletableFuture`, no asynchronous servlet and no thread pool may sit between
     * the host's handler and the module (AAP 0.2.4, 0.7.3). The acting principal is not an argument:
     * it lives in Clojure dynamic bindings the session middleware established for this request, on
     * this thread, and [BoundaryFacade] reads them from there. Handing the work to another thread
     * compiles cleanly, throws nothing, and answers wrongly -- the facade would see the unbound
     * defaults and decide permissions for an anonymous caller.
     *
     * ### The continuation's own return value is propagated, and that is load-bearing
     *
     * Whichever continuation is invoked, THIS METHOD RETURNS WHAT IT RETURNED. A three-arity Ring
     * handler's return value is not the response as far as a real adapter is concerned -- Jetty
     * reads the response off `respond` and discards the return -- so returning `null` here looks
     * harmless and is not. Every handler in the retained chain propagates it: `enforce-authentication`
     * (`src/metabase/api/routes/common.clj`), `-route-map-handler`
     * (`src/metabase/api/util/handlers.clj:18-25`), `ensure-scopes-checked`
     * (`src/metabase/api/macros/scope.clj:72-82`) and `HandlerWithOpenAPISpec.invoke`
     * (`src/metabase/api/open_api.clj:41-42`) all end in the inner call, so the value travels back
     * out to whoever invoked the outermost handler. Metabase's own test client is that caller and it
     * uses the returned value AS the response: `test/metabase/test/http_client.clj:407` invokes the
     * composed handler with `coerce-mock-response-body` as `respond` and a throwing `raise`, and
     * takes the expression's value. Dropping it makes every assertion in
     * `test/metabase/bookmarks/api_test.clj` read a nil response and report `status null` -- with no
     * exception anywhere, because nothing actually failed. Returning it costs nothing and keeps a
     * mounted module indistinguishable from a `defendpoint` namespace under both callers.
     *
     * @param ringRequest the host's request map.
     * @param respond the Ring success continuation; invoked with the response map.
     * @param raise the Ring failure continuation; invoked with the escaping throwable.
     * @param handler the module to dispatch to.
     * @return whatever the single invoked continuation returned.
     */
    public fun dispatch(ringRequest: Any?, respond: IFn, raise: IFn, handler: ModuleHandler): Any? =
        dispatch(ringRequest, respond, raise, handler::handle)

    /**
     * [dispatch] over a function rather than a whole [ModuleHandler].
     *
     * The same four steps, the same guarantees, and the form to use when the module call is already
     * wrapped -- a scope-guarded handler, or a recording stand-in in a test. Keeping one
     * implementation for both is what makes "`respond` is invoked in exactly one place" checkable by
     * reading this file.
     *
     * [handle] is nullable in its result for the reason the overload above records: `null` is the
     * module declining the request, and it reaches `respond` as `nil`.
     */
    public fun dispatch(ringRequest: Any?, respond: IFn, raise: IFn, handle: (HostRequest) -> HostResponse?): Any? {
        val ringResponse: Any? =
            try {
                // `?.let` rather than a branch: a null module result must reach `respond` as nil,
                // and routing it through `toRingResponse` would build `{:status nil ...}` instead.
                handle(toHostRequest(ringRequest))?.let(::toRingResponse)
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                // Deliberately broad, and deliberately not rethrown: `raise` is the host's own
                // failure continuation and the retained handler wrappers hand it every `Throwable`
                // they catch (`src/metabase/api/common.clj:321-326`). Narrowing to `Exception` would
                // leave an `Error` to kill the request thread with no response at all.
                // Returned, not discarded: see the return-value contract on the overload above.
                return raise.invoke(failure)
            }
        return respond.invoke(ringResponse)
    }

    // =============================================================================================
    // Phase 4 -- the OpenAPI contribution
    //
    // POSITION POLICY, stated once. Every rule below was read out of the host's own schemas in
    // `src/metabase/api/open_api.clj`, and every one of them is load-bearing: the root document
    // generator declares its return value to conform to `::spec` and marks it closed (`:326-331`),
    // and the generated artifact is linted by a blocking build script -- so a key of the wrong TYPE
    // is not a cosmetic difference. Verified rather than assumed: this converter's output was
    // validated against `:metabase.api.open-api/spec` through the real route-map composition.
    //
    //   KEYWORD keys
    //     :paths, :components, :schemas                                    ::spec, ::components  308-315, 300-303
    //     the HTTP method under a path                        ::method [:enum :get :post ...]     77-78
    //     the path-item keys -- :operationId :summary :description
    //     :parameters :responses, and optional :requestBody :tags
    //     :deprecated                                                      ::path-item            282-291
    //     the parameter keys -- :name :in :description :required :schema    ::parameter            254-261
    //     every key inside a schema -- :type :enum :minimum :properties
    //     :items :required :format :$ref and the rest                      ::parameter.schema     230-252
    //
    //   STRING keys
    //     the children of :paths                                           ::path :string         74-75
    //     the children of :responses -- "200", "2XX", "default"            ::path-item.responses  270-280
    //     the children of :content -- "application/json"                   ::path-item...         263-268
    //     the children of :components -> :schemas                          ::components           300-303
    //     the children of a schema's :properties and :definitions          ...schema.object       143-149
    //
    //   KEYWORD values -- the two enums that are declared over keywords rather than strings
    //     :in    -> :query :header :path :cookie                           ::parameter.in         83-84
    //     :type  -> :string :number :integer :boolean :null :object :array  ::parameter.type       80-81
    //
    //   LEAVES, untouched
    //     :enum members, :required entries, :tags entries, :operationId, :summary, :description,
    //     :$ref, :format, :minimum, :deprecated. `:format` is left a STRING deliberately: the schema
    //     admits both spellings, `[:enum :binary "binary" :byte "byte" ...]` (`:105`), so the string
    //     the module supplies already validates and lifting it would be a change for its own sake.
    //
    // TWO RULES THAT ARE NOT ABOUT VALIDATION AT ALL
    //
    //   * THE ROOT KEYS MUST BE KEYWORDS OR THE MERGE THROWS. `route-map->open-api-spec` transduces
    //     every handler's contribution with `medley.core/deep-merge` into a `(sorted-map)`
    //     (`src/metabase/api/util/handlers.clj:27-38`). A sorted map compares its keys, every other
    //     handler contributes keyword root keys, and comparing a String to a Keyword raises a
    //     `ClassCastException` from the comparator -- an error that names neither this module nor the
    //     key that caused it.
    //   * AND NO SINGLE MAP MAY MIX THE TWO. The generator rewrites EVERY map in the finished
    //     document into a sorted map, `(walk/postwalk ... (into (sorted-map) x))`
    //     (`src/metabase/api/docs.clj:22-31`), so the same comparator reaches every level. A map with
    //     one keyword key and one string key therefore fails wherever it sits, however valid the
    //     schema would consider it. Each position above is consistently one or the other, and the
    //     conversion below keeps them that way.
    // =============================================================================================

    /**
     * Converts a module's OpenAPI description into the Clojure data the host's documentation
     * protocol expects.
     *
     * ### Why this exists at all
     *
     * Not for completeness. The host's protocol is extended to `Object` with a throw -- "Handler does
     * not implement OpenAPISpec: did you forget to wrap it in handler-with-open-api-spec?"
     * (`src/metabase/api/open_api.clj:27-31`) -- and `root-open-api-object` walks EVERY handler in
     * the route map (`:326-345`). A mounted handler whose contribution is missing or malformed
     * therefore does not merely omit its own paths: it makes `GET /api/docs/openapi.json` throw and
     * breaks the blocking `generate-openapi` and `lint-openapi` scripts for the whole repository
     * (`package.json:531-532`) -- a gate with nothing to do with bookmarks (AAP 0.7.4).
     *
     * ### What may be contributed
     *
     * `:paths` and `:components`, and nothing else. `root-open-api-object` assoc's `:openapi`,
     * `:info`, `:security` and `[:components :securitySchemes]` itself, and declares its result to
     * conform to a closed `::spec` (`:326-345`), so any other root key -- or a pre-filled one of
     * those -- risks failing that conformance. A contribution may legitimately carry `:paths` alone: the
     * retained per-namespace generator's `:components` is an empty `{:schemas {}}` that deep-merges
     * to nothing, and the root object creates its own `:components` regardless. An unrecognised root
     * key is rejected here, where the message can name it, rather than downstream in a malli
     * explanation of the entire API document.
     *
     * ### The prefix is the module's business, not this function's
     *
     * The path keys arrive already absolute -- `"/api/bookmark"`, `"/api/bookmark/ordering"`,
     * `"/api/bookmark/{model}/{id}"` -- because the value handed to [ModuleHandler.openApiSpec] is
     * the FULLY CONCATENATED prefix: the generator descends the route map accumulating prefixes and
     * calls each handler with `(str prefix next-prefix)`
     * (`src/metabase/api/util/handlers.clj:31`), starting from `"/api"`
     * (`src/metabase/api/open_api.clj:332`). Nothing is concatenated, stripped or normalised here.
     *
     * @param spec the module's description: plain `String`-keyed maps, lists, strings, numbers,
     *   booleans and nulls.
     * @return the same description as Clojure data, keyed per the position policy above.
     * @throws IllegalArgumentException on an unrecognised root key, a method or `type` outside the
     *   host's enums, a value where a map or list was required, or a leaf of a type the module
     *   contract does not permit. Every message names the position that failed.
     */
    public fun toRingOpenApiSpec(spec: Map<String, Any?>): IPersistentMap =
        clojureMap(
            spec.map { (key, value) ->
                when (key) {
                    KEY_PATHS -> keyword(KEY_PATHS) to convertPaths(value)
                    KEY_COMPONENTS -> keyword(KEY_COMPONENTS) to convertComponents(value)
                    else -> throw IllegalArgumentException(
                        "An OpenAPI contribution may carry \"$KEY_PATHS\" and \"$KEY_COMPONENTS\" only, " +
                            "but it carries \"$key\". The root document generator supplies openapi, info, " +
                            "security and components.securitySchemes itself and validates the result " +
                            "against a closed schema.",
                    )
                }
            },
        )

    /** `:paths` -- string path keys, each mapping to that path's operations. */
    private fun convertPaths(source: Any?): IPersistentMap =
        stringKeyedMap(source, CONTEXT_PATHS) { operations -> convertOperations(operations) }

    /**
     * One path's operations: keyword method keys, validated against `::method` (`:77-78`).
     *
     * Validation is not decoration. An unrecognised method would keywordize happily and then fail
     * the closed root schema with an error about a map-of entry rather than about a typo, so it is
     * rejected here where the message can name both the method and the path item it came from.
     */
    private fun convertOperations(source: Any?): IPersistentMap =
        clojureMap(
            mapEntriesOf(source, CONTEXT_PATH_ITEM).map { (rawMethod, operation) ->
                val method = requireName(rawMethod, CONTEXT_PATH_ITEM).lowercase()
                if (method !in HTTP_METHODS) {
                    throw IllegalArgumentException(
                        "\"$method\" is not an OpenAPI method. The host's schema admits " +
                            "${HTTP_METHODS.joinToString()} and nothing else.",
                    )
                }
                keyword(method) to convertPathItem(operation)
            },
        )

    /** One operation: `::path-item` (`:282-291`). All keys are keywords. */
    private fun convertPathItem(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_OPERATION) { key, value ->
            when (key) {
                KEY_PARAMETERS -> listValue(value, CONTEXT_PARAMETERS) { parameter -> convertParameter(parameter) }
                KEY_REQUEST_BODY -> convertRequestBody(value)
                KEY_RESPONSES -> convertResponses(value)
                else -> convertData(value)
            }
        }

    /** One parameter: `::parameter` (`:254-261`). `:in` is a keyword VALUE. */
    private fun convertParameter(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_PARAMETER) { key, value ->
            when (key) {
                KEY_IN -> enumKeyword(value, KEY_IN, PARAMETER_LOCATIONS)
                KEY_SCHEMA -> convertSchema(value)
                else -> convertData(value)
            }
        }

    /** `:requestBody` -- `::path-item.request-body` admits `:content` only (`:263-268`). */
    private fun convertRequestBody(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_REQUEST_BODY) { key, value ->
            when (key) {
                KEY_CONTENT -> convertContent(value)
                else -> convertData(value)
            }
        }

    /** `:responses` -- STRING status keys such as `"200"` or `"2XX"` (`:270-280`). */
    private fun convertResponses(source: Any?): IPersistentMap =
        stringKeyedMap(source, CONTEXT_RESPONSES) { response -> convertResponse(response) }

    /** One response: `:description` is required by the schema; `:content` nests media types. */
    private fun convertResponse(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_RESPONSE) { key, value ->
            when (key) {
                KEY_CONTENT -> convertContent(value)
                else -> convertData(value)
            }
        }

    /** `:content` -- STRING media-type keys, each holding a `{:schema ...}` map (`:263-268`). */
    private fun convertContent(source: Any?): IPersistentMap =
        stringKeyedMap(source, CONTEXT_CONTENT) { mediaType -> convertMediaType(mediaType) }

    /** One media type's `{:schema ...}`. */
    private fun convertMediaType(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_MEDIA_TYPE) { key, value ->
            when (key) {
                KEY_SCHEMA -> convertSchema(value)
                else -> convertData(value)
            }
        }

    /**
     * `:components` -- `:schemas` only.
     *
     * `:securitySchemes` is rejected rather than converted: `root-open-api-object` writes it itself
     * (`src/metabase/api/open_api.clj:341-345`), so a module contributing one would either be
     * overwritten or would collide, and neither outcome is worth discovering in a generated artifact.
     */
    private fun convertComponents(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_COMPONENTS) { key, value ->
            when (key) {
                KEY_SCHEMAS -> stringKeyedMap(value, CONTEXT_SCHEMAS) { schema -> convertSchema(schema) }
                else -> throw IllegalArgumentException(
                    "A module's \"$KEY_COMPONENTS\" may carry \"$KEY_SCHEMAS\" only, but it carries " +
                        "\"$key\". The root document generator owns securitySchemes.",
                )
            }
        }

    /**
     * A schema object: `::parameter.schema` and the typed variants it dispatches to (`:86-252`).
     *
     * Every key becomes a keyword. The values that are not plain data are recursed into by position:
     *
     *  - `:type` becomes a keyword, validated against `::parameter.type` (`:80-81`);
     *  - `:properties` and `:definitions` are `[:map-of :string schema]` (`:143-149`), so their keys
     *    stay strings and their values are schemas;
     *  - `:items` is either one schema or a sequence of them, for a tuple (`:156-161`);
     *  - `:oneOf`, `:anyOf` and `:allOf` are sequences of schemas (`:190-212`);
     *  - `:additionalProperties` is either `false` or a schema (`:144-147`).
     *
     * Anything else is treated as data, and an unrecognised key whose value is a map is treated as a
     * nested schema -- which is what an unrecognised map-valued key in a schema object is, in
     * OpenAPI, nine times out of ten. Genuinely free-form data belongs under `:enum`, `:default` or
     * `:const`, which are handled as data above.
     */
    private fun convertSchema(source: Any?): IPersistentMap =
        keywordKeyedMap(source, CONTEXT_SCHEMA) { key, value ->
            when {
                key == KEY_TYPE -> enumKeyword(value, KEY_TYPE, SCHEMA_TYPES)
                key == KEY_ITEMS -> convertItems(value)
                key == KEY_ADDITIONAL_PROPERTIES -> convertAdditionalProperties(value)
                key in SCHEMA_MAP_OF_SCHEMA_KEYS -> stringKeyedMap(value, key) { schema -> convertSchema(schema) }
                key in SCHEMA_LIST_OF_SCHEMA_KEYS -> listValue(value, key) { schema -> convertSchema(schema) }
                key in SCHEMA_DATA_KEYS -> convertData(value)
                value is Map<*, *> -> convertSchema(value)
                else -> convertData(value)
            }
        }

    /** `:items` is one schema, or -- for a tuple -- a sequence of them (`:156-161`). */
    private fun convertItems(source: Any?): Any =
        if (source is Map<*, *>) {
            convertSchema(source)
        } else {
            listValue(source, KEY_ITEMS) { schema -> convertSchema(schema) }
        }

    /** `:additionalProperties` is `false`, or a schema (`:144-147`). */
    private fun convertAdditionalProperties(source: Any?): Any =
        if (source is Boolean) source else convertSchema(source)

    /**
     * Plain JSON data: a string, a number, a boolean, `null`, or a list or map of the same.
     *
     * Keys inside a data map stay STRINGS -- data is not a schema and its keys are not structural --
     * and a leaf of any other type is rejected. The rejection is the module contract stated at the
     * seam: [ModuleHandler.openApiSpec] promises "maps keyed by `String`, lists, strings, numbers,
     * booleans and `null` -- and nothing framework-specific", and a stray object would otherwise
     * reach the JSON writer and be rendered by whatever `toString` it happens to have.
     */
    private fun convertData(source: Any?): Any? =
        when (source) {
            null -> null
            is String, is Boolean, is Number -> source
            is Map<*, *> -> stringKeyedMap(source, CONTEXT_DATA) { element -> convertData(element) }
            is Iterable<*> -> clojureVector(source.map { element -> convertData(element) })
            else -> throw IllegalArgumentException(
                "An OpenAPI value is ${describe(source)}. A module's description carries strings, " +
                    "numbers, booleans, nulls, lists and maps only.",
            )
        }

    /** A map whose keys stay strings and whose values are converted by [transform]. */
    private fun stringKeyedMap(source: Any?, context: String, transform: (Any?) -> Any?): IPersistentMap =
        clojureMap(
            mapEntriesOf(source, context).map { (key, value) ->
                requireName(key, context) to transform(value)
            },
        )

    /**
     * A map whose keys become keywords and whose values are converted by [transform], which receives
     * the key's name so it can dispatch on position.
     */
    private fun keywordKeyedMap(
        source: Any?,
        context: String,
        transform: (String, Any?) -> Any?,
    ): IPersistentMap =
        clojureMap(
            mapEntriesOf(source, context).map { (key, value) ->
                val name = requireName(key, context)
                keyword(name) to transform(name, value)
            },
        )

    /** A sequential position, converted elementwise into a Clojure vector. */
    private fun listValue(source: Any?, context: String, transform: (Any?) -> Any?): IPersistentVector =
        when (source) {
            is Iterable<*> -> clojureVector(source.map { element -> transform(element) })
            else -> throw IllegalArgumentException(
                "Expected \"$context\" to be a list, got ${describe(source)}.",
            )
        }

    /**
     * One of the two enum positions the host declares over keywords rather than strings.
     *
     * Validated against the host's own member list, because an out-of-range value keywordizes
     * silently and then fails the closed root schema with a message about a multi-schema dispatch.
     */
    private fun enumKeyword(source: Any?, key: String, permitted: Set<String>): Any {
        val value = textOf(source)
            ?: throw IllegalArgumentException(
                "An OpenAPI \"$key\" is ${describe(source)}; it must be one of " +
                    "${permitted.joinToString()}.",
            )
        if (value !in permitted) {
            throw IllegalArgumentException(
                "\"$value\" is not a permitted OpenAPI \"$key\". The host's schema admits " +
                    "${permitted.joinToString()} and nothing else.",
            )
        }
        return keyword(value)
    }

    /** A map key's name, for a position where a key must be nameable. */
    private fun requireName(key: Any?, context: String): String =
        textOf(key)
            ?: throw IllegalArgumentException(
                "A key in \"$context\" is ${describe(key)}; keys there are strings.",
            )

    // =============================================================================================
    // Clojure construction
    //
    // The two builders every conversion above ends in. `RT.map` and `RT.vector` are Clojure's own
    // Java entry points for building a persistent map and a persistent vector -- the same values
    // Clojure's own literals produce -- so nothing downstream can tell a converted structure from a
    // hand-written one.
    // =============================================================================================

    /**
     * Builds a Clojure map from key/value pairs, preserving encounter order.
     *
     * `RT.map` checks for duplicate keys and throws on one, which is exactly the behaviour wanted:
     * the only way a duplicate can arise here is a conversion that mapped two distinct source keys
     * onto one -- two header names that differ only in case, say -- and that is a fault worth
     * failing on rather than silently resolving in favour of whichever came last.
     *
     * The spread is how a Kotlin caller reaches Clojure's variadic builder, and the array copy it
     * costs is one small array per converted map. The alternative -- calling a concrete map
     * implementation's array constructor directly to avoid the spread -- would also take over
     * `RT.map`'s choice BETWEEN implementations, producing a linear-lookup array map for a large
     * schema collection where Clojure's own reader would have produced a hash map. Matching what a
     * Clojure literal produces matters more here than one array copy during conversion.
     */
    @Suppress("SpreadOperator")
    private fun clojureMap(entries: List<Pair<Any, Any?>>): IPersistentMap {
        val flattened = arrayOfNulls<Any?>(entries.size * 2)
        var index = 0
        for ((key, value) in entries) {
            flattened[index++] = key
            flattened[index++] = value
        }
        return RT.map(*flattened)
    }

    /** Builds a Clojure vector, preserving order. Spread as in [clojureMap], for the same reason. */
    @Suppress("SpreadOperator")
    private fun clojureVector(elements: List<Any?>): IPersistentVector = RT.vector(*elements.toTypedArray())

    // =============================================================================================
    // Constants
    //
    // `const val` throughout, so every one is inlined at its use site and no initialization-order
    // question arises between these and the lazy keywords above.
    // =============================================================================================

    /** Ring request key: the HTTP method, as a lower-case keyword. */
    private const val KEY_REQUEST_METHOD = "request-method"

    /** Ring request key: the path remainder the route map rewrote for the mounted handler. */
    private const val KEY_PATH_INFO = "path-info"

    /** Ring request key: the full request URI; the fallback for [KEY_PATH_INFO]. */
    private const val KEY_URI = "uri"

    /** Ring request key: the raw query string. */
    private const val KEY_QUERY_STRING = "query-string"

    /** Ring request and response key: the header map. */
    private const val KEY_HEADERS = "headers"

    /** Ring request and response key: the entity. */
    private const val KEY_BODY = "body"

    /** Ring response key: the status code. */
    private const val KEY_STATUS = "status"

    /** Sanitized error body key: the client-visible text, as every retained error body names it. */
    private const val KEY_MESSAGE = "message"

    /** Sanitized error body key: the identifier shared with the protected ERROR log record. */
    private const val KEY_ERROR_ID = "error_id"

    /** Shared empty body for a request that carries no entity. Zero-length, so sharing is safe. */
    private val EMPTY_BODY = ByteArray(0)

    /**
     * The request header whose value decides how a `String` `:body` is treated.
     *
     * Lower case because that is how Ring keys its header map and how the host's own middleware spells
     * the lookup -- `(get headers "content-type")`,
     * `src/metabase/server/middleware/json.clj:94-96`.
     */
    private const val HEADER_CONTENT_TYPE = "content-type"

    /**
     * The host's JSON media-type test, character for character.
     *
     * Copied from `parse-json-or-exc`'s `#"^application/(.+?\+)?json"`
     * (`src/metabase/server/middleware/json.clj:94-96`) rather than restated, because [requestBody]
     * and that function have to agree about which bodies the host decoded: one rule, applied in two
     * places, is the only arrangement in which they cannot drift. Kotlin's [Regex] compiles the same
     * `java.util.regex` syntax Clojure's `re-find` uses, so `containsMatchIn` and `re-find` are the
     * same statement about the same pattern -- including its case sensitivity, which is load-bearing
     * (see [carriesJsonMediaType]).
     */
    private val JSON_MEDIA_TYPE_PATTERN = Regex("^application/(.+?\\+)?json")

    /** The host namespace holding the JSON encoder this file borrows. Not a type name. */
    private const val JSON_NAMESPACE = "metabase.util.json"

    /** `encode`, the one-argument arity of which returns the JSON string (`util/json.clj:64-67`). */
    private const val JSON_ENCODE_VAR = "encode"

    /** Qualified rendering, so a re-encoding failure names the function that produced it. */
    private const val QUALIFIED_JSON_ENCODE = "$JSON_NAMESPACE/$JSON_ENCODE_VAR"

    /**
     * Stack size, in bytes, of the thread [encodeOnDeepStack] retries a re-encode on: 16 MiB.
     *
     * Sized from a measurement against the host's own cheshire 6.2.0 and jackson 2.21.5, not from a
     * guess: writing a body nested 999 deep with a cold, interpreted generator overflows a 1 MiB
     * stack -- roughly a JVM default -- and succeeds on 2 MiB. The depth is bounded at 1000 by the
     * host's own parser, so this is eight times the worst case the host can deliver, and the margin
     * covers the frames of whatever middleware is below the seam. Reserved rather than committed, so
     * the cost of a thread that is never created is nothing at all.
     */
    private const val DEEP_ENCODE_STACK_BYTES = 16L * 1024L * 1024L

    /**
     * Name of that thread, so a stack dump taken during the retry says what the thread is for.
     *
     * A fixed name rather than a numbered one: only one such thread can exist per request and it is
     * joined before the call returns, so a counter would add a shared mutable to buy nothing.
     */
    private const val DEEP_ENCODE_THREAD_NAME = "metabase-compat-deep-json-encode"

    /** The host namespace holding the security-header builder this file borrows. Not a type name. */
    private const val SECURITY_NAMESPACE = "metabase.server.middleware.security"

    /**
     * `security-headers`, whose zero-argument arity is the one an error response uses.
     *
     * Its parameter list is `[& {:keys [origin nonce frame-ancestors allow-cache? ...]}]`
     * (`src/metabase/server/middleware/security.clj:482-488`), so calling it with no arguments
     * applies every default -- no origin, NO NONCE, `frame-ancestors :none`, `allow-cache? false` --
     * which is precisely what `mw.exceptions/api-exception-response` relies on at `:59`.
     */
    private const val SECURITY_HEADERS_VAR = "security-headers"

    /** Qualified rendering, so a seeding failure names the function that produced it. */
    private const val QUALIFIED_SECURITY_HEADERS = "$SECURITY_NAMESPACE/$SECURITY_HEADERS_VAR"

    /**
     * The status window in which a module's response is seeded with the host's error headers.
     *
     * Inclusive at both ends, and no wider: [toRingResponse]'s client-error section records why a
     * 2xx, a 3xx and a 5xx are each deliberately outside it.
     */
    private const val CLIENT_ERROR_MIN = 400
    private const val CLIENT_ERROR_MAX = 499

    /** The separator that delimits the tokens of an HTTP header name. */
    private const val HEADER_NAME_SEPARATOR = '-'

    /** OpenAPI root key: the path map. */
    private const val KEY_PATHS = "paths"

    /** OpenAPI root key: the reusable-component container. */
    private const val KEY_COMPONENTS = "components"

    /** The one `components` child a module may contribute. */
    private const val KEY_SCHEMAS = "schemas"

    /** Path-item key: the parameter list. */
    private const val KEY_PARAMETERS = "parameters"

    /** Path-item key: the request body. */
    private const val KEY_REQUEST_BODY = "requestBody"

    /** Path-item key: the response map, keyed by status string. */
    private const val KEY_RESPONSES = "responses"

    /** Request-body and response key: the media-type map. */
    private const val KEY_CONTENT = "content"

    /** Media-type and parameter key: the schema. */
    private const val KEY_SCHEMA = "schema"

    /** Parameter key whose VALUE is a keyword. */
    private const val KEY_IN = "in"

    /** Schema key whose VALUE is a keyword. */
    private const val KEY_TYPE = "type"

    /** Schema key: the element schema, or a sequence of them for a tuple. */
    private const val KEY_ITEMS = "items"

    /** Schema key: `false`, or a schema. */
    private const val KEY_ADDITIONAL_PROPERTIES = "additionalProperties"

    /** `::method` -- the methods the host's schema admits (`src/metabase/api/open_api.clj:77-78`). */
    private val HTTP_METHODS: Set<String> = setOf("get", "post", "put", "delete", "patch")

    /** `::parameter.in` (`src/metabase/api/open_api.clj:83-84`). */
    private val PARAMETER_LOCATIONS: Set<String> = setOf("query", "header", "path", "cookie")

    /** `::parameter.type` (`src/metabase/api/open_api.clj:80-81`). */
    private val SCHEMA_TYPES: Set<String> =
        setOf("string", "number", "integer", "boolean", "null", "object", "array")

    /** Schema keys holding `[:map-of :string schema]` (`src/metabase/api/open_api.clj:143-149`). */
    private val SCHEMA_MAP_OF_SCHEMA_KEYS: Set<String> = setOf("properties", "definitions")

    /** Schema keys holding a sequence of schemas (`src/metabase/api/open_api.clj:190-212`). */
    private val SCHEMA_LIST_OF_SCHEMA_KEYS: Set<String> = setOf("oneOf", "anyOf", "allOf")

    /**
     * Schema keys whose values are plain data rather than nested schemas.
     *
     * Enumerated rather than inferred, because two of them decide a type question: a schema
     * object's `:required` is a list of property NAMES while a parameter's `:required` is a boolean,
     * and `:enum` members are the JSON values themselves -- the five bookmark model names are
     * strings and must stay strings, since the retained generator produces them from a Malli
     * `[:enum "card" ...]` (`src/metabase/bookmarks/api.clj:14-17`).
     */
    private val SCHEMA_DATA_KEYS: Set<String> =
        setOf(
            "enum",
            "const",
            "default",
            "description",
            "format",
            "optional",
            "title",
            "example",
            "examples",
            "pattern",
            "required",
            "minimum",
            "maximum",
            "minLength",
            "maxLength",
            "minItems",
            "maxItems",
            "uniqueItems",
            "additionalItems",
            "\$ref",
        )

    /** Named positions, used only to make a conversion failure say where it happened. */
    private const val CONTEXT_REQUEST_HEADERS = "the Ring request's :headers"
    private const val CONTEXT_SECURITY_HEADERS = "the host's $QUALIFIED_SECURITY_HEADERS result"
    private const val CONTEXT_PATHS = "paths"
    private const val CONTEXT_PATH_ITEM = "a path item"
    private const val CONTEXT_OPERATION = "an operation"
    private const val CONTEXT_PARAMETERS = "parameters"
    private const val CONTEXT_PARAMETER = "a parameter"
    private const val CONTEXT_REQUEST_BODY = "requestBody"
    private const val CONTEXT_RESPONSES = "responses"
    private const val CONTEXT_RESPONSE = "a response"
    private const val CONTEXT_CONTENT = "content"
    private const val CONTEXT_MEDIA_TYPE = "a media type"
    private const val CONTEXT_COMPONENTS = "components"
    private const val CONTEXT_SCHEMAS = "components.schemas"
    private const val CONTEXT_SCHEMA = "a schema"
    private const val CONTEXT_DATA = "an OpenAPI data value"

    // =============================================================================================
    // Shared helpers
    // =============================================================================================

    /**
     * Interns a keyword through [ClojureRuntime], which is this module's single interop primitive.
     *
     * Deliberately not `Keyword.intern` directly: the point of routing through [ClojureRuntime] is
     * that its validation applies (a blank name, or a name containing `/`, is rejected where it is
     * introduced rather than surfacing later as a malformed key), and that this file adds no second
     * lookup path to audit.
     */
    private fun keyword(name: String): Any = ClojureRuntime.keyword(null, name)

    /**
     * Reads one key out of a Ring map.
     *
     * The [IPersistentMap] branch is the production path -- a Ring request is a Clojure map, and
     * `valAt` is the lookup Clojure itself performs. The [Map] branch follows it for a request map
     * built by hand in a test; a Clojure map satisfies both, and the first branch claims it.
     */
    private fun ringValue(ringRequest: Any?, key: Any): Any? =
        when (ringRequest) {
            is IPersistentMap -> ringRequest.valAt(key)
            is Map<*, *> -> ringRequest[key]
            else -> throw IllegalArgumentException(
                "Expected a Ring map, got ${describe(ringRequest)}. A mounted handler is called with " +
                    "the request map the host's middleware stack built.",
            )
        }

    /**
     * Reads one key out of a value that MAY be a Ring map, answering `null` when it is not one.
     *
     * The total counterpart of [ringValue], and the two are deliberately both present. [ringValue]
     * throws on a non-map because it serves the conversions, where a request that is not a map is a
     * fault worth naming. This one serves the diagnostic and response-inspection paths --
     * [requestUri] and [responseStatus] -- which run while something has already gone wrong, or on a
     * `nil` response a module returned to decline the request. Both must answer rather than throw:
     * `(update nil :headers f)` is legal Clojure and a declining handler's `nil` reaches this file as
     * a matter of course.
     */
    private fun readRingValue(source: Any?, key: Any): Any? =
        when (source) {
            is IPersistentMap -> source.valAt(key)
            is Map<*, *> -> source[key]
            else -> null
        }

    /**
     * The entries of a map-valued position, in encounter order.
     *
     * A Clojure map implements `java.util.Map`, so one branch serves both it and a hand-built map.
     */
    private fun mapEntriesOf(source: Any?, context: String): List<Pair<Any?, Any?>> =
        when (source) {
            is Map<*, *> -> source.entries.map { entry -> entry.key to entry.value }
            else -> throw IllegalArgumentException("Expected $context to be a map, got ${describe(source)}.")
        }

    /**
     * A header value as a list of strings: one element for a single value, several for a collection.
     *
     * `null` yields an empty list, which the caller reads as "this header is not present" rather
     * than as "this header has no values" -- the distinction [HostRequest.headers] insists on. A
     * `nil` INSIDE a collection is skipped for the same reason, while every other element is
     * rendered as text: Ring carries header values as strings, and a value that somehow is not one
     * is still worth passing on rather than dropping, since the module -- not this seam -- is the
     * one that knows whether it matters.
     */
    private fun headerValuesOf(value: Any?): List<String> =
        when (value) {
            null -> emptyList()
            is String -> listOf(value)
            is Iterable<*> -> value.mapNotNull { element -> element?.let { textOf(it) ?: it.toString() } }
            else -> listOf(value.toString())
        }

    /**
     * The string form of a value that may legitimately be either a [String] or a [Keyword].
     *
     * Returns `null` for anything else, leaving the caller to raise an error that names the
     * position -- which produces a far better message than a blanket `toString()` would.
     */
    private fun textOf(value: Any?): String? =
        when (value) {
            is String -> value
            is Keyword -> value.name
            else -> null
        }

    /**
     * Clojure's notion of truth: everything except `nil` and `false`.
     *
     * Needed because [requestPathInfo] mirrors `some-fn`, which falls through on `false` as well as
     * on `nil` -- and because an empty string, which a Kotlin `isNotEmpty()` test would reject, is
     * truthy in Clojure and must be used rather than skipped.
     */
    private fun isTruthy(value: Any?): Boolean = value != null && value != false

    /**
     * A value's type and content, for an error message. Never throws, and never dumps a whole body.
     */
    private fun describe(value: Any?): String =
        when (value) {
            null -> "nil"
            is String -> "the string \"${value.take(DESCRIBE_LIMIT)}\""
            else -> "an instance of ${value.javaClass.name}"
        }

    /** How much of a string to quote back in an error message. */
    private const val DESCRIBE_LIMIT = 60
}
