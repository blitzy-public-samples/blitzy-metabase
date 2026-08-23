/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/ScopeGuard.kt
 *
 * Re-applies the one security control the port would otherwise drop in silence.
 *
 * WHY THIS FILE EXISTS
 * -------------------------------------------------------------------------------------
 * `api.macros/defendpoint` does more than route. An endpoint that declares no `:scope` is
 * wrapped automatically with `metabase.api.macros.scope/ensure-scopes-checked`
 * (`src/metabase/api/macros.clj:654,661`), whose job is to stop a narrowly-scoped
 * authorization token reaching an endpoint that never declared which scope it needs. None
 * of the four retained bookmarks endpoints declares one -- `:get "/"`, `:post
 * "/:model/:id"`, `:delete "/:model/:id"` and `:put "/ordering"` at lines 37, 48, 64 and
 * 80 of `src/metabase/bookmarks/api.clj` -- so all four carry that protection today, and
 * the host's `+auth` wrapper does NOT supply it. A raw handler mounted behind `+auth`
 * would therefore LOSE a control the current endpoints enforce: AAP 0.2.4 freezes the
 * wire format "and its security controls", and AAP 0.9.3 records this as the one MUST-NOT
 * the request could not have anticipated.
 *
 * FIDELITY CUTS BOTH WAYS -- WHICH IS THE WHOLE POINT
 * -------------------------------------------------------------------------------------
 * Omitting the guard loses a control all four endpoints enjoy today. Applying it to the
 * whole `/bookmark` prefix invents a 403 where the router answers 404 or 405, for exactly
 * the callers the control exists to constrain. Both break AAP 0.9.2's "MUST NOT break the
 * public REST/OpenAPI contract for /api/bookmark", in opposite directions, and only the
 * operation-aware form is correct.
 *
 * The granularity is not a judgement call, it is read off the retained implementation.
 * `defendpoint`'s middleware runs AFTER an operation has matched: `middleware-forms`
 * attaches the middleware per endpoint (`src/metabase/api/macros.clj:661`) and the comment
 * two lines below it -- "Scope goes last: a scope rejection must respond 403 before
 * multipart parses the body to tempfiles" (`:668-669`) -- describes ordering *within one
 * matched endpoint's* stack. So today a scoped token asking for an unknown path under
 * `/api/bookmark`, or for a known path with an unsupported method, never reaches a scope
 * check at all: it falls through to the router's own 404 or 405. This guard reproduces
 * that by matching first and guarding second (AAP 0.5.2).
 *
 * THE VAR, AND ITS EASILY CONFUSED SIBLING
 * -------------------------------------------------------------------------------------
 * `src/metabase/api/macros/scope.clj` defines two middlewares and this file must apply the
 * second of them:
 *
 *   * `enforce-scope` (`:33-59`) -- WRONG ONE HERE. Signature `(fn [required-scope] (fn
 *     [handler] ...))`, i.e. it needs a declared scope string, and its rejection body is
 *     `{:error "unsupported_scope" :message "Insufficient scope for this operation."}`. It
 *     is what `defendpoint` applies to an endpoint that DOES declare `:scope` (`:660`).
 *     None of the four bookmarks endpoints does, so it has no call site here at all.
 *   * `ensure-scopes-checked` (`:61-82`) -- THE ONE. Signature `(fn [handler] ...)`: a
 *     plain one-argument middleware factory returning a three-arity Ring handler. This is
 *     what `defendpoint` applies to a scope-less endpoint (`:661`), so it is what parity
 *     requires.
 *
 * DELEGATION, NOT REPLICATION (AAP 0.2.4)
 * -------------------------------------------------------------------------------------
 * The decision itself is never restated in Kotlin. For a reader's orientation only, the
 * retained middleware passes through when the request's `:token-scopes` is absent, when it
 * contains the `::unrestricted` sentinel, or when `:token-scopes-checked` is already
 * truthy, and otherwise responds 403 with `{:error "scope_not_permitted" ...}`. Those
 * strings appear in this file exclusively in prose such as this: reimplementing the
 * predicate would duplicate a security rule and freeze today's wording into a second
 * place, so a change on the retained side would silently stop being reflected here. This
 * file decides ONE thing -- whether the request matched a published operation -- and hands
 * everything else to Clojure. It is also why this file never invokes the Ring `respond` or
 * `raise` functions: on the reject path `ensure-scopes-checked` calls `respond` itself.
 *
 * WHERE THIS SITS RELATIVE TO THE SEAM (AAP 0.4.1)
 * -------------------------------------------------------------------------------------
 * One of exactly five sources in this module permitted to NAME a host-runtime type -- with
 * `ClojureRuntime.kt`, `RingTypes.kt`, `BoundaryFacadeImpl.kt` and `RingEntryPoint.kt` --
 * and it uses that permission for four `clojure.lang` types and nothing else. No Spring,
 * Jakarta servlet, Exposed or Jackson type appears (none is on this module's compile
 * classpath), and no `metabase.bookmarks` type appears either: a ported module is
 * discovered through `ModuleHandler` and its operation list arrives here as plain strings.
 *
 * Ring map access is confined to reading two keys for matching, which is unavoidable and
 * is all that happens: converting a request into a `HostRequest`, or a `HostResponse` back
 * into a Ring response, belongs to `RingTypes` and is not duplicated here.
 *
 * RULES POSITION
 * -------------------------------------------------------------------------------------
 * No user-specified rules were provided for this project -- `review_rules` reports exactly
 * that -- so no rule governs this file, and its absence is not licence to lower the bar.
 * What binds instead is the AAP: 0.9.2's MUST-NOTs, 0.2.4's frozen security controls and
 * synchronous-dispatch prohibition, 0.5.2's per-operation granularity, and 0.10.2's scope
 * rows, where `RingEntryPointTest` asserts the three cases (matched and narrowly scoped is
 * rejected, matched and unrestricted succeeds, unmatched is passed through) and the
 * differential suite adds unmatched-path and unmatched-method rows.
 */

package metabase.compat

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.ILookup
import clojure.lang.Named

/**
 * Re-applies the retained `ensure-scopes-checked` middleware to a mounted module handler,
 * per matched operation.
 *
 * ## Usage
 *
 * One call, at mount time, from `RingEntryPoint` -- between the module's Ring handler and
 * the OpenAPI wrapper:
 *
 * ```
 * val guarded: IFn = ScopeGuard.wrap(module.operations, moduleRingHandler)
 * ```
 *
 * The operation list is passed in rather than read from a [ModuleHandler] here, so the
 * guard has no dependency on the SPI and a test can drive it with a synthetic list --
 * which is how the matching audit is exercised without a Metabase runtime at all.
 *
 * ## What it decides, and what it delegates
 *
 * Exactly one decision is taken in Kotlin: does this request match one of the operations
 * the module published? On a match the request is handed to the retained middleware, which
 * decides whether to reject it. On no match the request goes straight to the module, so
 * the module answers precisely as the retained implementation does -- a 404 for an unknown
 * path, a 405 for an unsupported method -- instead of being converted into a 403 by a
 * guard that never applied to it in the first place.
 *
 * ## Threading and initialization
 *
 * The returned handler is immutable after construction and safe for concurrent use. Every
 * request is served **synchronously on the calling thread**: no executor, no future and no
 * thread pool sits anywhere in this file. That is a contract rather than an implementation
 * detail (AAP 0.2.4, 0.7.3) -- the acting principal lives in host dynamic bindings
 * established for this request on this thread, and the retained middleware reads the
 * request map it is handed, so moving the work off this thread would make the guard
 * inspect one request while the facade authorized another.
 *
 * Nothing touches the host runtime when this object, or a handler it returns, is
 * constructed. [wrap] does string work only. The retained var is resolved on the first
 * request that actually matches an operation, through [ClojureRuntime], which is what
 * keeps `RingEntryPoint` usable from a build-time-reachable code path: the route map that
 * names it is an unconditional top-level definition
 * (`src/metabase/api_routes/routes.clj:172,182`), evaluated by the release AOT sweep and
 * by `generate-openapi` as well as by a running server, and loading a Metabase namespace
 * there would open a connection pool in a build step that has no database.
 *
 * @see ModuleHandler.operations for the published format this guard matches against, and
 *   for the same granularity rule stated from the module's side.
 */
public object ScopeGuard {

    // -----------------------------------------------------------------------------------
    // The retained surface this file touches: one var, in one namespace.
    // -----------------------------------------------------------------------------------

    /** Namespace holding the retained scope middlewares. */
    private const val SCOPE_NAMESPACE: String = "metabase.api.macros.scope"

    /**
     * The middleware factory this guard applies, `ensure-scopes-checked`
     * (`src/metabase/api/macros/scope.clj:61`).
     *
     * NOT `enforce-scope` (`:33`), which is a different function with a different
     * signature -- it takes a required-scope string and returns the middleware factory --
     * and a different rejection body. `defendpoint` uses that one only for an endpoint
     * that declares `:scope`; every bookmarks endpoint declares none, so this is the
     * applicable control. The file header sets both out side by side.
     */
    private const val ENSURE_SCOPES_CHECKED_VAR: String = "ensure-scopes-checked"

    // -----------------------------------------------------------------------------------
    // The Ring request keys this file reads, and the only ones it reads.
    // -----------------------------------------------------------------------------------

    /** Ring's HTTP method key. Its value is a lower-case keyword such as `:get`. */
    private const val REQUEST_METHOD_KEY: String = "request-method"

    /**
     * Ring's path-info key, already rewritten to be RELATIVE to the module's route prefix.
     *
     * The host's route map dispatches on the first path segment and associates the
     * remainder back onto the request before calling the mounted handler
     * (`src/metabase/api/util/handlers.clj:18-25`), so what arrives here is `"/"`,
     * `"/card/42"` or `"/ordering"` -- never `"/api/bookmark/card/42"`. The published
     * operation patterns are relative for the same reason.
     */
    private const val PATH_INFO_KEY: String = "path-info"

    /**
     * Ring's absolute request URI, consulted only when [PATH_INFO_KEY] is absent.
     *
     * The fallback exists to keep this guard and `RingTypes` reading the path by the SAME
     * rule the host itself uses, `(some-fn :path-info :uri)`
     * (`src/metabase/api/util/handlers.clj:20`). Were the two to disagree, a request the
     * module matched and served could skip the scope check -- the one asymmetry that would
     * lose the control while every test still passed. On the production path the fallback
     * never fires, because the dispatching handler always associates the rewritten path.
     */
    private const val URI_KEY: String = "uri"

    // -----------------------------------------------------------------------------------
    // Path and pattern grammar.
    // -----------------------------------------------------------------------------------

    /** Path segment separator, in both request paths and operation patterns. */
    private const val PATH_SEPARATOR: Char = '/'

    /** Separator between the method and the path pattern in a published operation string. */
    private const val METHOD_PATTERN_SEPARATOR: Char = ' '

    /** Opening delimiter of a variable pattern segment, as in `{model}`. */
    private const val PLACEHOLDER_OPEN: Char = '{'

    /** Closing delimiter of a variable pattern segment. */
    private const val PLACEHOLDER_CLOSE: Char = '}'

    /**
     * Wraps [handler] so that a request matching one of [operations] is scope-checked by
     * the retained middleware, and anything unmatched is passed through untouched.
     *
     * ### The returned value
     *
     * A three-arity Ring handler: an [IFn] whose `invoke(request, respond, raise)` is the
     * only arity it implements, because that is the only arity the host calls. The route
     * map's dispatching handler invokes exactly that shape
     * (`src/metabase/api/util/handlers.clj:19-23`) and the OpenAPI wrapper forwards
     * exactly that shape (`src/metabase/api/open_api.clj:41-42`). Any other arity raises
     * Clojure's own `ArityException` from [AFn], which names the arity that was attempted
     * -- a better outcome than a silently accepted call this file could not serve
     * correctly.
     *
     * ### Failing fast, at mount time
     *
     * Every operation string is parsed and validated here, once, rather than per request.
     * A malformed entry is rejected outright instead of being skipped, and an empty list is
     * rejected too: either would leave some or all of the module's operations
     * unguarded, and a lost security control that reports nothing is precisely the failure
     * this file exists to prevent. `ModuleHandler.operations` states the same obligation
     * from the module's side -- the list must be constant, complete and non-empty.
     *
     * @param operations the module's published operations, each `"<METHOD>
     *   <relative-path-pattern>"`, for example `"POST /{model}/{id}"`. See
     *   [ModuleHandler.operations] and [Operation.parse] for the exact grammar.
     * @param handler the mounted module handler to guard; invoked with the request
     *   unchanged, on the calling thread.
     * @return a three-arity Ring handler applying the guard per matched operation.
     * @throws IllegalArgumentException if [operations] is empty or holds a malformed entry.
     */
    public fun wrap(operations: List<String>, handler: IFn): IFn {
        require(operations.isNotEmpty()) {
            "ScopeGuard was given no operations to match. A module publishes its operations so that " +
                "each one can be scope-checked the way defendpoint checks it (src/metabase/api/" +
                "macros.clj:661); an empty list would silently leave every operation unguarded."
        }
        return GuardedHandler(operations.map { specification -> Operation.parse(specification) }, handler)
    }

    /**
     * One published operation, parsed once: an HTTP method and a segment-wise path pattern.
     *
     * Instances are immutable, thread-safe and produced only by [parse]. The type is public
     * so that the matching rules below can be asserted directly, with no Clojure runtime
     * and no Metabase namespace in sight -- the four bookmarks operations against `"/"`,
     * `"/ordering"`, `"/card/42"`, `"/card/42/extra"`, `"/orderingX"`, `"/ordering/"` and a
     * `PATCH` on a known path, where the last four must all be unmatched.
     *
     * @property method the upper-cased HTTP method this operation serves.
     * @property pattern the relative path pattern exactly as published, for diagnostics.
     */
    public class Operation private constructor(
        public val method: String,
        public val pattern: String,
        private val segments: List<String>,
    ) {

        /**
         * True when [requestMethod] and [requestPath] identify this operation.
         *
         * ### Method comparison
         *
         * Case-insensitive, and surrounding whitespace on the argument is ignored. The
         * pattern side is already upper-cased by [parse]; the request side arrives from
         * Ring as a lower-case keyword such as `:get`, so normalising one side only would
         * match nothing at all. The comparison is otherwise exact: `GET` does not match
         * `HEAD`, and an unsupported method on a known path is deliberately unmatched, so
         * the module keeps answering it as the retained router does.
         *
         * ### Path comparison is SEGMENT-WISE, and that is load-bearing
         *
         * Both sides are split on `/`, the segment counts must be equal, a literal segment
         * must be equal (case-sensitively, as the retained router compares it), and a
         * `{name}` segment matches any ONE non-empty segment. Neither a regular expression
         * over the whole string nor a `startsWith` prefix test is used, and the difference
         * is observable:
         *
         * | Pattern             | Path               | Result   | Why                          |
         * |---------------------|--------------------|----------|------------------------------|
         * | `/`                 | `/`                | match    | both have zero segments      |
         * | `/ordering`         | `/ordering`        | match    | literal segment              |
         * | `/{model}/{id}`     | `/card/42`         | match    | two placeholders             |
         * | `/{model}/{id}`     | `/card/42/extra`   | NO match | three segments against two   |
         * | `/ordering`         | `/orderingX`       | NO match | literal is not a prefix test |
         * | `/ordering`         | `/ordering/`       | NO match | trailing slash adds a segment|
         *
         * The trailing-slash decision is deliberate and is the faithful one: the retained
         * routes are Compojure/Clout patterns, which would not have matched `/ordering/`
         * either, so a request carrying one falls through to the module -- and therefore to
         * the same 404 it gets today -- rather than being scope-checked as though it had
         * matched. A prefix test would have accepted both `/orderingX` and `/ordering/`,
         * over-applying the guard to requests the retained implementation never guarded.
         *
         * The root operation `GET /` is the case worth stating explicitly: the host's
         * `split-path` returns `[path "/"]` when the path has no second slash
         * (`src/metabase/api/util/handlers.clj:12-16`), so `GET /api/bookmark` arrives here
         * as a path of exactly `"/"` -- zero segments on both sides, which matches.
         *
         * A path that does not begin with `/` cannot match anything. Ring's rewritten path
         * always does (the host substitutes `"/"` where there is no remainder), so this
         * only excludes values no production request produces.
         *
         * @param requestMethod the request's HTTP method, in any case.
         * @param requestPath the request's path, RELATIVE to the module's route prefix.
         */
        public fun matches(requestMethod: String, requestPath: String): Boolean =
            method.equals(requestMethod.trim(), ignoreCase = true) && matchesPath(requestPath)

        /** `"<METHOD> <pattern>"` -- the published form, so diagnostics round-trip. */
        override fun toString(): String = "$method$METHOD_PATTERN_SEPARATOR$pattern"

        /**
         * Segment-wise path comparison. Split, compare counts, then compare pairwise; a
         * path with no leading `/` yields no segment list and so cannot match.
         */
        private fun matchesPath(requestPath: String): Boolean {
            val requestSegments = splitSegments(requestPath) ?: return false
            return requestSegments.size == segments.size &&
                segments.indices.all { index -> segmentMatches(segments[index], requestSegments[index]) }
        }

        /**
         * A placeholder matches any single non-empty segment; a literal must be equal.
         *
         * The non-empty requirement is what stops `//42` from satisfying `/{model}/{id}`
         * with an empty model, which would then reach the module as a request the retained
         * router would never have routed.
         */
        private fun segmentMatches(patternSegment: String, requestSegment: String): Boolean =
            if (isPlaceholder(patternSegment)) {
                requestSegment.isNotEmpty()
            } else {
                patternSegment == requestSegment
            }

        public companion object {

            /**
             * Parses one published operation string, for example `"POST /{model}/{id}"`.
             *
             * ### Grammar, enforced rather than assumed
             *
             * An HTTP method of ASCII letters only, a space, then a path pattern that
             * begins with `/`, contains no whitespace of its own, has no empty segment --
             * which rules out both `//` and a trailing slash -- and whose variable segments
             * are complete `{name}` forms with a non-empty name. Literal segments may not
             * contain a brace, so `{model` or `mo{del}` is rejected as the typo it is
             * rather than being matched literally and never matching anything. Whitespace
             * around the whole string, and around the pattern after the first space, is
             * trimmed rather than rejected: a published list is authored by hand and a
             * stray space is not a routing difference.
             *
             * The method is upper-cased here, once, so no allocation happens per request
             * and [matches] can compare without normalising the pattern side.
             *
             * ### Why a malformed entry throws rather than being skipped
             *
             * Skipping it would leave that operation unguarded: requests to it would be
             * passed through as "unmatched", losing the scope check that the retained
             * endpoint has today, and nothing would report the omission. Throwing surfaces
             * the typo at mount time, where a stack trace names the offending string.
             *
             * @param specification the published operation string.
             * @return the parsed operation.
             * @throws IllegalArgumentException if [specification] does not satisfy the
             *   grammar above; the message quotes the offending string.
             */
            public fun parse(specification: String): Operation {
                val trimmed = specification.trim()
                val separatorIndex = trimmed.indexOf(METHOD_PATTERN_SEPARATOR)
                require(separatorIndex > 0) {
                    malformed(specification, "expected \"<METHOD> <relative-path>\", such as \"GET /\"")
                }
                val method = trimmed.substring(0, separatorIndex).uppercase()
                require(method.all { character -> character in 'A'..'Z' }) {
                    malformed(specification, "\"$method\" is not an HTTP method (ASCII letters only)")
                }
                val pattern = trimmed.substring(separatorIndex + 1).trim()
                require(pattern.none { character -> character.isWhitespace() }) {
                    malformed(specification, "the path pattern \"$pattern\" contains whitespace")
                }
                val segments = requireNotNull(splitSegments(pattern)) {
                    malformed(specification, "the pattern \"$pattern\" must begin with '$PATH_SEPARATOR'")
                }
                require(segments.none(String::isEmpty)) {
                    malformed(
                        specification,
                        "the path pattern \"$pattern\" has an empty segment: neither a doubled nor a " +
                            "trailing '$PATH_SEPARATOR' is a routable pattern",
                    )
                }
                require(segments.all(::isWellFormedSegment)) {
                    malformed(
                        specification,
                        "the path pattern \"$pattern\" has a malformed segment: a variable segment is " +
                            "written \"${PLACEHOLDER_OPEN}name$PLACEHOLDER_CLOSE\" and a literal segment " +
                            "carries no brace",
                    )
                }
                return Operation(method, pattern, segments)
            }

            /**
             * Splits a path into its segments, or returns `null` when it does not begin
             * with `/`.
             *
             * `"/"` yields the empty list, which is what makes the root operation `GET /`
             * comparable to every other pattern by segment count rather than by a special
             * case. The distinction between "no segments" and "not a path" is carried by
             * the nullability, so a caller cannot conflate the two.
             */
            private fun splitSegments(path: String): List<String>? =
                if (path.startsWith(PATH_SEPARATOR)) {
                    val remainder = path.substring(1)
                    if (remainder.isEmpty()) emptyList() else remainder.split(PATH_SEPARATOR)
                } else {
                    null
                }

            /** A complete `{name}` form, as [parse] has already validated. */
            private fun isPlaceholder(segment: String): Boolean =
                segment.startsWith(PLACEHOLDER_OPEN) && segment.endsWith(PLACEHOLDER_CLOSE)

            /** A well-formed `{name}` placeholder, or a literal carrying no brace. */
            private fun isWellFormedSegment(segment: String): Boolean = when {
                segment.startsWith(PLACEHOLDER_OPEN) ->
                    segment.endsWith(PLACEHOLDER_CLOSE) &&
                        segment.length > 2 &&
                        hasNoBrace(segment.substring(1, segment.length - 1))
                else -> hasNoBrace(segment)
            }

            /** True when [text] contains neither placeholder delimiter. */
            private fun hasNoBrace(text: String): Boolean =
                text.none { character -> character == PLACEHOLDER_OPEN || character == PLACEHOLDER_CLOSE }

            /** One message shape for every rejected operation string. */
            private fun malformed(specification: String, reason: String): String =
                "Malformed module operation \"$specification\": $reason. Operations are published by " +
                    "ModuleHandler.operations and each one must be matchable, because an operation this " +
                    "guard cannot match silently loses the scope check its retained endpoint has today."
        }
    }

    /**
     * The Ring handler [wrap] returns: match, then either guard or pass through.
     *
     * A [clojure.lang.AFn] subclass overriding the three-argument `invoke` only. That is
     * the arity the host's dispatching handler calls
     * (`src/metabase/api/util/handlers.clj:19-23`) and the arity the OpenAPI wrapper
     * forwards (`src/metabase/api/open_api.clj:41-42`), and inheriting every other arity
     * from `AFn` means an unexpected one raises Clojure's own `ArityException` rather than
     * being served by a code path that never considered it. `RingEntryPoint` builds a
     * handler of the same shape for the same reason, and the two are deliberately
     * consistent.
     *
     * Both delegates are three-arity Ring handlers, so dispatch is one virtual call on the
     * request thread. Nothing here reads the request body, copies the request map or
     * touches the response.
     *
     * @param operations the parsed published operations, matched in order.
     * @param moduleHandler the mounted module handler, used directly for anything unmatched
     *   and wrapped by the retained middleware for anything matched.
     */
    private class GuardedHandler(
        private val operations: List<Operation>,
        private val moduleHandler: IFn,
    ) : AFn() {

        /**
         * The retained middleware applied to [moduleHandler], resolved on first need.
         *
         * Memoized for two reasons, one of which is fidelity rather than performance.
         * `defendpoint` applies `ensure-scopes-checked` ONCE per endpoint, when the
         * endpoint is defined (`src/metabase/api/macros.clj:661` through
         * `apply-middleware`, `:672-679`), and the middleware closes over nothing
         * request-specific -- it reads its keys from the request map it is handed -- so
         * wrapping once and reusing is exactly what the retained implementation does.
         * Re-wrapping per request would also allocate a closure per request for no reason.
         *
         * Lazy because construction must not touch the host runtime: see the object-level
         * note on the route map being an unconditional top-level definition. `by lazy`
         * defaults to synchronized publication, which is the once-and-only-once guarantee
         * wanted here under concurrent first requests.
         */
        private val scopeCheckedHandler: Lazy<IFn> = lazy { applyEnsureScopesChecked() }

        /** Ring's method key, interned lazily for the same reason as [scopeCheckedHandler]. */
        private val requestMethodKeyword: Lazy<Any> =
            lazy { ClojureRuntime.keyword(null, REQUEST_METHOD_KEY) }

        /** Ring's relative-path key. */
        private val pathInfoKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, PATH_INFO_KEY) }

        /** Ring's absolute-URI key, read only as the documented fallback. */
        private val uriKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, URI_KEY) }

        /**
         * Serves one request: `(handler request respond raise)`.
         *
         * On a match the retained middleware decides, and it is the one that calls
         * [respond] on a rejection. On no match the module is called with the request
         * untouched. Either way this returns whatever the delegate returns, on the calling
         * thread, having invoked neither [respond] nor [raise] itself.
         *
         * Nothing is caught here. If the retained var cannot be resolved -- the namespace
         * absent, say -- the failure propagates to the host's own error handling, which
         * fails the request closed. Swallowing it would serve a matched operation with no
         * scope check at all: a security control lost quietly, which is the one outcome
         * this file exists to prevent.
         */
        override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? {
            val matched: Boolean = matchesPublishedOperation(request)
            val delegate: IFn = if (matched) scopeCheckedHandler.value else moduleHandler
            return delegate.invoke(request, respond, raise)
        }

        /** `"<METHOD> <pattern>"` entries this guard protects, for diagnostics. */
        override fun toString(): String = "ScopeGuard$operations"

        /**
         * Invokes `(ensure-scopes-checked handler)` and checks the shape of what comes back.
         *
         * `ensure-scopes-checked` is a one-argument middleware factory
         * (`src/metabase/api/macros/scope.clj:61-82`): it takes a handler and returns a
         * three-arity Ring handler, so this is a single one-argument invocation and the
         * result must itself be an [IFn]. The cast is checked rather than assumed because
         * the alternative -- an unchecked cast that fails later, inside `invoke` -- would
         * report a `ClassCastException` from the request path with nothing to say about the
         * var that produced it.
         */
        private fun applyEnsureScopesChecked(): IFn {
            val factory: IFn = ClojureRuntime.fn(SCOPE_NAMESPACE, ENSURE_SCOPES_CHECKED_VAR)
            val wrapped: Any? = factory.invoke(moduleHandler)
            return wrapped as? IFn
                ?: error(
                    "$SCOPE_NAMESPACE/$ENSURE_SCOPES_CHECKED_VAR returned " +
                        "${wrapped?.javaClass?.name ?: "nil"} rather than a Ring handler. It is " +
                        "expected to be a one-argument middleware factory returning a three-arity " +
                        "handler; the retained definition must have changed shape.",
                )
        }

        /**
         * True when the request identifies one of the published operations.
         *
         * A request whose method or path cannot be established is reported as UNMATCHED,
         * which passes it through to the module. That is the parity-preserving direction:
         * such a request cannot correspond to any operation, so the module answers it as
         * the retained implementation does -- typically 404 -- whereas guarding it would
         * turn that answer into a 403 for scoped callers, the very over-application this
         * guard is shaped to avoid. It is unreachable on the production path in any case:
         * Ring guarantees both keys, and the host's dispatching handler had to read the
         * path successfully in order to reach this handler at all
         * (`src/metabase/api/util/handlers.clj:20-23`).
         */
        private fun matchesPublishedOperation(request: Any?): Boolean {
            val method: String? = methodOf(request)
            val path: String? = pathOf(request)
            return method != null &&
                path != null &&
                operations.any { operation -> operation.matches(method, path) }
        }

        /**
         * Ring's `:request-method` as an upper-case method name, or `null` if unusable.
         *
         * The value is normally a lower-case Clojure keyword, so the name is taken through
         * [Named] -- which both keywords and symbols implement -- rather than through
         * `toString`, whose keyword rendering carries a leading colon and would compare
         * equal to nothing. A plain string is accepted too, which costs one branch and
         * makes a hand-built request map behave the way its author expects.
         */
        private fun methodOf(request: Any?): String? {
            val raw: Any? = valueAt(request, requestMethodKeyword)
            val name: String? = when (raw) {
                is Named -> raw.name
                is CharSequence -> raw.toString()
                else -> null
            }
            return name?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        }

        /**
         * The request path, preferring the rewritten relative `:path-info` and falling back
         * to `:uri` -- the host's own `(some-fn :path-info :uri)` rule, for the reason
         * [URI_KEY] records.
         */
        private fun pathOf(request: Any?): String? =
            stringAt(request, pathInfoKeyword) ?: stringAt(request, uriKeyword)

        /** A non-blank string value at [key], or `null`. */
        private fun stringAt(request: Any?, key: Lazy<Any>): String? =
            (valueAt(request, key) as? CharSequence)?.toString()?.takeIf(String::isNotBlank)

        /**
         * Reads one key out of the host's request.
         *
         * [ILookup] is the interface that declares `valAt`, and every Ring request
         * satisfies it: a Clojure map implements it through `IPersistentMap`, and so does a
         * `defrecord`-based request map, which some middleware produces. Testing the
         * narrowest interface that answers the question therefore covers more shapes than
         * testing a concrete map type would, while naming a host type only in a file
         * permitted to do so.
         *
         * The [Map] branch is for a request assembled in a test from an ordinary JVM map;
         * it scans entries because a star-projected map cannot be indexed, and the scan is
         * over the handful of keys such a fixture carries. It is deliberately not the first
         * branch: a Clojure map is also a `java.util.Map`, and `valAt` is the lookup its own
         * runtime uses.
         *
         * Anything else -- including `null` -- yields `null`, which [matchesPublishedOperation]
         * treats as unmatched.
         */
        private fun valueAt(request: Any?, key: Lazy<Any>): Any? = when (request) {
            is ILookup -> request.valAt(key.value)
            is Map<*, *> -> request.entries.firstOrNull { entry -> entry.key == key.value }?.value
            else -> null
        }
    }
}
