/*
 * metabase.bookmarks.BookmarksModule
 *
 * The service-provider entry point of the ported `bookmarks` module: the one class the retained
 * host discovers, the owner of the module's Spring context, and the adapter that turns one host
 * request into one host response.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------------
 * The implementation of `metabase.compat.ModuleHandler` named by the module jar's provider
 * descriptor at `META-INF/services/metabase.compat.ModuleHandler`. AAP §0.5.1 states its whole
 * job in one line -- "`ModuleHandler` implementation: `routePrefix = "/bookmark"`, the four
 * `operations` entries, stores `HostServices`, owns context lifecycle and dispatch" -- and this
 * file does exactly that and nothing else. There is no business logic here: no SQL, no facade
 * call, no data-transfer mapping and no status-code decision. Those belong to the controller,
 * the service, the repositories and the exception handler, each of which this class reaches only
 * by having built the context they live in.
 *
 * SEAM POSITION (AAP §0.2.4)
 * -------------------------------------------------------------------------------------------
 * Four `metabase.compat` types are named below -- `ModuleHandler`, `HostServices`, `HostRequest`
 * and `HostResponse` -- and every one of them is on the eight-type SPI allow-list that
 * `backend/build.gradle.kts` enforces. No other compat type may appear, and the four host-adapter
 * classes a reader might reach for by name are exactly the ones that are forbidden: they are
 * compat internals, they are on this module's compile classpath because
 * `compileOnly(project(":clojure-compat"))` puts every compat class there, and they would compile
 * cleanly here. The gate is not the dependency declaration but the bytecode constant-pool check,
 * which reads compiled output and so catches an import, a fully-qualified reference, a local and a
 * method signature alike, plus a string-literal scan that closes reflective lookup by name.
 *
 * No retained-runtime type appears here either, in any form. That is a property of the SPI rather
 * than of this file's discipline: a `HostRequest` in and a `HostResponse` out is all that crosses,
 * so there is no host value here to hold (AAP §0.2.4, "no Clojure value crosses the seam").
 *
 * STANDARDS IN FORCE
 * -------------------------------------------------------------------------------------------
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that --
 * so no rule governs this file, and its absence is not licence to lower the bar (AAP §0.8,
 * §0.11.2). What binds instead:
 *
 *  - AAP §0.9.2 MUST-NOT: do not break the public REST/OpenAPI contract for `/api/bookmark`. This
 *    class publishes the operation set the scope guard matches against and the OpenAPI fragment
 *    the documentation walk consumes, and it carries every response back untouched -- so all three
 *    of the ways that contract can be broken from here are addressed on the members below.
 *  - AAP §0.9.2 Interop Boundary: the module reaches retained code only through `BoundaryFacade`.
 *    This class does not call the facade at all; identity and authorization are the service
 *    layer's concern, and the facade arrives here only as an opaque member of [HostServices] on
 *    its way into the context.
 *  - AAP §0.2.4: one seam enforced on bytecode; no host value crosses it; the wire format and its
 *    security controls are frozen; synchronous dispatch only; no schema authority.
 *  - AAP §0.7.3: the acting principal lives in thread-local retained state, so dispatch is
 *    synchronous or it is wrong.
 *  - AAP §0.10: REST parity, Interop Boundary fidelity, a fully ported assertion set with CI
 *    green, and no collateral change.
 */

package metabase.bookmarks

import jakarta.servlet.ServletContext
import java.util.regex.PatternSyntaxException
import metabase.bookmarks.config.OpenApiDescriptors
import metabase.bookmarks.service.BookmarkTargets
import metabase.bookmarks.servlet.HostServletRequest
import metabase.bookmarks.servlet.HostServletResponse
import metabase.compat.HostRequest
import metabase.compat.HostResponse
import metabase.compat.HostServices
import metabase.compat.ModuleHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.web.servlet.DispatcherServlet

/**
 * The `bookmarks` module, as the retained host sees it.
 *
 * One instance serves the whole process: the host's service loader constructs it, calls [init]
 * once, and then calls [handle] once per request for the life of the JVM. [openApiSpec] is driven
 * by documentation tooling rather than by traffic and is answered from static data at any point,
 * initialized or not.
 *
 * ## Why this is a `class` and not an `object`
 *
 * The host discovers implementations with `ServiceLoader.load(ModuleHandler::class.java, loader)`,
 * and the service loader instantiates a provider **reflectively, through a public no-argument
 * constructor**. A Kotlin `object` has a private constructor, so it would be found and then fail
 * to instantiate -- a failure that reports itself as a service-configuration error and says
 * nothing about the declaration that caused it. Hence a plain class with the implicit public
 * no-argument constructor, and hence also no constructor parameters: there is nowhere for the
 * service loader to get an argument from. Every dependency this class has arrives later, through
 * [init].
 *
 * ## The constructor does no work, deliberately
 *
 * The service loader instantiates **every** provider it finds while iterating, before any
 * [routePrefix] has been compared and long before [init] is called. So nothing here builds a
 * context, reads a resource, touches [HostServices] or opens a connection at construction time,
 * and there is no initializer block at all. The two properties below are assigned from companion
 * constants, which is the whole of what construction costs.
 *
 * ## [routePrefix] and [operations] are readable on an uninitialized instance
 *
 * Both are consumed *before* [init]: discovery reads [routePrefix] to choose between providers,
 * and the host's scope guard reads [operations] to decide which requests carry the authorization
 * scope check. Both are therefore constants -- not lazy values, not values derived from the
 * context, and not values that depend on anything a served request establishes.
 *
 * ## Threading
 *
 * [handle] runs concurrently on every host request thread that arrives, from the moment [init]
 * returns. The single piece of mutable state is the [ModuleRuntime] holder, published through one
 * `@Volatile` field written under [lifecycleLock]; every field inside the holder is a `val`
 * assigned before publication. Dispatch therefore reads one volatile reference and takes no lock:
 * a lock on the request path would serialize every `/api/bookmark` request in the host JVM for no
 * benefit, since nothing after initialization mutates.
 *
 * ## What this class refuses to do
 *
 * It does not reshape a response. It does not add, remove or rewrite a header. It does not
 * translate an exception. It does not hand work to another thread. Each of those refusals is
 * stated on the member it applies to, with the reason, because each of them is a way this pilot
 * could quietly break the frozen `/api/bookmark` contract while every test that exists still
 * passed.
 *
 * @see ModuleHandler for the frozen five-member contract this class implements.
 * @see BookmarksApplication for the Boot bootstrap [init] delegates the context to.
 */
class BookmarksModule : ModuleHandler {

    /**
     * Everything [init] establishes, in one immutable value published as a unit.
     *
     * A single holder rather than four independently volatile fields, so that a request thread
     * either sees a fully built runtime or sees none: with separate fields, a reader could observe
     * a non-null context beside a not-yet-written dispatcher and fail with a null-pointer
     * exception whose stack trace pointed at dispatch rather than at the race. Every member is a
     * `val`, so publishing the holder publishes its contents.
     */
    private class ModuleRuntime(
        /**
         * The host capabilities as handed in, kept because AAP §0.5.1 makes storing them part of
         * this class's job and because [init] compares against it to describe a duplicate call
         * precisely. Deliberately not unpacked here: the facade and the `DataSource` reach the
         * module's collaborators as Spring beans, through the context, and this class reads
         * neither.
         */
        val host: HostServices,
        /** The refreshed, verified Boot context. Never closed by this class while it is usable. */
        val context: ConfigurableApplicationContext,
        /** The sole initialized dispatcher, resolved once so no request performs a bean lookup. */
        val dispatcherServlet: DispatcherServlet,
        /**
         * The context the [dispatcherServlet] was initialized against, taken from its own
         * `ServletConfig`. Every request adapter is built against this instance, so a request sees
         * exactly the servlet context its handler was registered in.
         */
        val servletContext: ServletContext,
    )

    /**
     * One published operation, parsed once: an HTTP method and a segment-wise path pattern.
     *
     * Immutable, thread-safe, and produced only from an entry of [OPERATIONS] at class
     * initialization -- so a malformed entry fails when this class loads, naming the string, rather
     * than silently making an endpoint unreachable at run time.
     *
     * ### Why this exists here rather than being borrowed
     *
     * Compat parses the same list for the scope guard and has a type for it, but that type is a
     * compat *internal*: the eight SPI names this module may reference are `ModuleHandler`,
     * `HostServices`, `HostRequest`, `HostResponse`, `BoundaryFacade`, `TargetKind`, `AccessResult`
     * and `ContentCheck`, and the root build's bytecode constant-pool check fails this module's
     * build on any other `metabase.compat` reference (AAP §0.2.4). Reusing it is therefore not
     * available, and the rules are reproduced instead -- from the same published strings, so the two
     * cannot disagree about which requests the module owns.
     *
     * ### The rules, which are the retained router's
     *
     * The method comparison is exact once case is normalized: `GET` does not serve `HEAD`, and an
     * unsupported method on a known path is unmatched rather than "matched but wrong", because the
     * retained dispatch is keyed on the method (`src/metabase/api/macros.clj:715-766`) and produces
     * no `405` anywhere. Paths are compared SEGMENT-WISE, never as a prefix or a regular expression
     * over the whole path, and a parameter segment is compared against the pattern the published
     * operation carries for it -- [ITEM_PATH] is the one that carries any. `{model:…}` below stands
     * for that published alternation, elided only so the table stays readable:
     *
     * | Pattern                       | Path             | Result   | Why                              |
     * |-------------------------------|------------------|----------|----------------------------------|
     * | `/`                           | `/`              | match    | zero segments on both sides      |
     * | `/ordering`                   | `/ordering`      | match    | literal segment                  |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/42`       | match    | both parameters satisfy theirs   |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/42/extra` | NO match | three segments against two       |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/bogus/42`      | NO match | `bogus` is not a target kind     |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/CARD/42`       | NO match | the retained regex is case-exact |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/0`        | NO match | `{id}` admits no `0` first digit |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/-1`       | NO match | `{id}` admits no sign            |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/007`      | NO match | `{id}` admits no leading zero    |
     * | `/{model:…}/{id:[1-9][0-9]*}` | `/card/abc`      | NO match | `{id}` admits digits only        |
     * | `/ordering`                   | `/orderingX`     | NO match | a literal is not a prefix test   |
     * | `/ordering`                   | `/ordering/`     | NO match | a trailing slash adds a segment  |
     *
     * The root operation is the case worth stating: the host's `split-path` yields `"/"` when the
     * path has no second slash (`src/metabase/api/util/handlers.clj:12-16`), so `GET /api/bookmark`
     * arrives with a relative path of exactly `"/"` -- zero segments, which matches `GET /`. The
     * trailing-slash rejection is the faithful answer for the same reason the guard gives: the
     * retained routes are Clout patterns, which would not have matched `/ordering/` either.
     *
     * A parameter published without a pattern matches any ONE non-empty segment, so `//42` does not
     * satisfy `/{model}/{id}` with an empty model -- a request the retained router would never have
     * routed either. Both parameters of this module's item path do publish one; the fallback is what
     * keeps the grammar total rather than a case anything published today relies on.
     *
     * @property method the upper-cased HTTP method this operation serves.
     * @property pattern the pattern exactly as published, kept for diagnostics.
     * @property segments the published pattern's segments, parsed into matchers, in path order.
     */
    private class OwnedOperation private constructor(
        private val method: String,
        private val pattern: String,
        private val segments: List<PathSegmentMatcher>,
    ) {

        /**
         * True when [requestMethod] and [requestPath] identify this operation.
         *
         * @param requestMethod the request's method, in any case; [HostRequest.method] is already
         *   upper-cased, and normalizing anyway costs nothing and removes an assumption.
         * @param requestPath the request's path, RELATIVE to the module's route prefix.
         */
        fun matches(requestMethod: String, requestPath: String): Boolean =
            method.equals(requestMethod.trim(), ignoreCase = true) && matchesPath(requestPath)

        /** `"<METHOD> <pattern>"`, so a diagnostic round-trips to the published form. */
        override fun toString(): String = "$method $pattern"

        /** Split, compare counts, then compare pairwise; a path with no leading `/` cannot match. */
        private fun matchesPath(requestPath: String): Boolean {
            val requestSegments = splitSegments(requestPath) ?: return false
            return requestSegments.size == segments.size &&
                segments.indices.all { index -> segments[index].matches(requestSegments[index]) }
        }

        companion object {

            /**
             * Parses one published operation string, for example
             * `"POST /{model:card|dashboard}/{id:[1-9][0-9]*}"`.
             *
             * An ASCII-letter method, one space, then a pattern beginning with `/`, carrying no
             * whitespace, with no empty segment (which rules out both `//` and a trailing slash)
             * and whose segments are each a brace-free literal, a `{name}` form, or a
             * `{name:pattern}` form whose pattern compiles. That is the grammar
             * `ModuleHandler.operations` publishes, and it is reproduced here rather than borrowed
             * because the guard's own parser is a compat internal and not one of the eight SPI
             * types this module may name (AAP §0.2.4) -- but it reads the SAME strings, so the two
             * cannot disagree about which requests the module owns.
             *
             * A malformed entry throws rather than being skipped: skipping would leave a real
             * endpoint unowned, and the module would then decline requests it is supposed to serve
             * -- a 404 on a working endpoint, reported by nothing.
             *
             * Each validated segment is turned into a [PathSegmentMatcher], which is where a
             * `{name:pattern}` segment's pattern is compiled, once, at class initialization.
             *
             * @param specification the published operation string.
             * @return the parsed operation.
             * @throws IllegalArgumentException if the string does not satisfy that grammar; the
             *   message quotes it and gives the reason.
             */
            fun parse(specification: String): OwnedOperation {
                val trimmed = specification.trim()
                val separatorIndex = trimmed.indexOf(' ')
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
                    malformed(specification, "the pattern \"$pattern\" must begin with '/'")
                }
                require(segments.none(String::isEmpty)) {
                    malformed(
                        specification,
                        "the path pattern \"$pattern\" has an empty segment: neither a doubled nor a " +
                            "trailing '/' is a routable pattern",
                    )
                }
                return OwnedOperation(
                    method,
                    pattern,
                    segments.map { segment -> matcherFor(specification, segment) },
                )
            }

            /**
             * Splits a path into segments, or `null` when it does not begin with `/`.
             *
             * `"/"` yields the empty list, which is what makes the root operation comparable by
             * segment count instead of by a special case; the nullability keeps "no segments" and
             * "not a path" from being conflated.
             */
            private fun splitSegments(path: String): List<String>? =
                if (path.startsWith('/')) {
                    val remainder = path.substring(1)
                    if (remainder.isEmpty()) emptyList() else remainder.split('/')
                } else {
                    null
                }

            /**
             * Validates one already-non-empty segment and compiles it into a matcher.
             *
             * A segment that OPENS with `{` is a variable segment and is held to that form;
             * anything else is a literal, which is what makes `mo{del}` a rejected literal rather
             * than a variable segment with a strange name.
             */
            private fun matcherFor(specification: String, segment: String): PathSegmentMatcher =
                if (segment.startsWith('{')) {
                    variableMatcher(specification, segment)
                } else {
                    literalMatcher(specification, segment)
                }

            /** A literal segment: it must carry no brace, and it matches only itself. */
            private fun literalMatcher(specification: String, segment: String): PathSegmentMatcher {
                require(hasNoBrace(segment)) {
                    malformed(
                        specification,
                        "the literal segment \"$segment\" carries a brace: a variable segment is written " +
                            "\"{name}\" or \"{name:pattern}\" and must open the segment",
                    )
                }
                return PathSegmentMatcher(segment, parameter = false, parameterPattern = null)
            }

            /**
             * A variable segment: `{name}`, or `{name:pattern}` with the pattern compiled.
             *
             * The name is everything up to the FIRST colon, so a name cannot contain one and a
             * pattern may contain as many as a regular expression needs. Neither part may carry a
             * brace, because the outer pair delimits the segment -- so a repetition count is
             * written out as `[0-9][0-9]?` rather than as `[0-9]{1,2}`.
             */
            private fun variableMatcher(specification: String, segment: String): PathSegmentMatcher {
                require(segment.length >= MINIMUM_VARIABLE_LENGTH && segment.endsWith('}')) {
                    malformed(specification, "the variable segment \"$segment\" is not closed with '}'")
                }
                val declaration = segment.substring(1, segment.length - 1)
                require(hasNoBrace(declaration)) {
                    malformed(
                        specification,
                        "the variable segment \"$segment\" contains a nested brace: neither a parameter " +
                            "name nor its pattern may carry one, so a repetition count is written out " +
                            "(\"[0-9][0-9]?\" rather than \"[0-9]{1,2}\")",
                    )
                }
                val separatorIndex = declaration.indexOf(':')
                val name = if (separatorIndex < 0) declaration else declaration.substring(0, separatorIndex)
                require(name.isNotEmpty()) {
                    malformed(
                        specification,
                        "the variable segment \"$segment\" names no parameter: write \"{name}\" for any " +
                            "one non-empty segment",
                    )
                }
                val expression = if (separatorIndex < 0) null else declaration.substring(separatorIndex + 1)
                val compiled = expression?.let { pattern -> compiled(specification, segment, name, pattern) }
                return PathSegmentMatcher(segment, parameter = true, parameterPattern = compiled)
            }

            /**
             * Compiles a `{name:pattern}` segment's pattern, once.
             *
             * An empty pattern is malformed rather than silently unconstrained: `{id:}` reads as a
             * constraint and would behave as none. An expression the regex engine rejects is
             * malformed for the same reason -- the alternative is a segment that matches nothing,
             * which takes an endpoint out of service and reports it as a 404.
             *
             * `PatternSyntaxException` is itself an `IllegalArgumentException`, so it would already
             * have surfaced as one; it is wrapped so the message names the published specification,
             * which the engine's own message cannot, and kept as the cause so the engine's
             * description of the syntax error is not lost.
             */
            private fun compiled(
                specification: String,
                segment: String,
                name: String,
                expression: String,
            ): Regex {
                require(expression.isNotEmpty()) {
                    malformed(
                        specification,
                        "the variable segment \"$segment\" declares an empty pattern for \"$name\": write " +
                            "\"{$name}\" for any one non-empty segment, or give a pattern",
                    )
                }
                return try {
                    Regex(expression)
                } catch (invalid: PatternSyntaxException) {
                    throw IllegalArgumentException(
                        malformed(
                            specification,
                            "the pattern \"$expression\" of \"$segment\" is not a regular expression: " +
                                "${invalid.description} at index ${invalid.index}",
                        ),
                        invalid,
                    )
                }
            }

            /** True when [text] contains neither placeholder delimiter. */
            private fun hasNoBrace(text: String): Boolean =
                text.none { character -> character == '{' || character == '}' }

            /** One message shape for every rejected operation string. */
            private fun malformed(specification: String, reason: String): String =
                "Malformed bookmarks operation \"$specification\": $reason. The published operations are " +
                    "both the scope-check surface and the ownership boundary, so an entry that cannot be " +
                    "parsed would take an endpoint out of service silently."
        }
    }

    /**
     * One segment of a published pattern, as the ownership test compares it: a literal to be equalled,
     * or a parameter to be matched against the pattern the published segment carries.
     *
     * ### Why a parameter is not simply "any non-empty segment"
     *
     * Because the retained router's parameters are not. `api.macros/defendpoint` does not hand the
     * path parameters to Malli and leave the routing alone: it **infers a Clout route regex from the
     * same route-params schema** (`inferred-route-regexes`, `src/metabase/api/macros.clj:179-205`, via
     * `->matching-regex`, `src/metabase/api/common/internal.clj:34-64`) and compiles the route with
     * it (`clout/route-compile`, `src/metabase/api/macros.clj:736-737`). A request whose segment does
     * not satisfy that regex therefore matches no route at all: `find-matching-handler` returns
     * nothing and the namespace handler answers `(respond nil)`
     * (`src/metabase/api/macros.clj:773-775`), so the host's terminal 404 answers and the Malli
     * refusal at `src/metabase/bookmarks/api.clj:50-52` is never reached.
     *
     * A coarser ownership test here would make the module *answer* -- with a 400 validation envelope
     * -- requests the retained stack *declines*. That was measured on both legs and it was a REST
     * parity break, not a nicety: for `DELETE /api/bookmark/card/007` the two answers were 404 and
     * 204. `backend/bookmarks/PARITY.md` §10.8 records the measurement and this is the fix it names.
     *
     * ### Matching is whole-segment, case-exact, and applied to the RAW segment
     *
     * Three properties, each taken from how Clout applies the inferred regex rather than assumed.
     * Clout (2.2.1, reached transitively through compojure) wraps the supplied pattern in a group,
     * builds ONE pattern for the whole path, and matches it with `Matcher.matches` -- so a parameter
     * regex constrains its entire segment. [Regex.matches] has exactly that semantics, which is why
     * it is used here and `containsMatchIn` is not. No flag is set on either side, so `CARD` is not
     * `card`. And Clout matches before `decode-route-params` percent-decodes
     * (`src/metabase/api/macros.clj:742`), so both sides test the segment as it arrived on the wire:
     * `/card/%31` is declined rather than read as card 1.
     *
     * ### The pattern comes from the PUBLISHED segment, and that is the point
     *
     * There is no table of parameter patterns here. A `{model:…}` or `{id:…}` segment of
     * [OPERATIONS] carries its own pattern, [OwnedOperation.parse] compiles it, and this class holds
     * the result -- so the pattern this ownership test applies and the pattern compat's `ScopeGuard`
     * applies are the same published characters, and neither can be narrowed without the other.
     * That is what closed the residual `PARITY.md` §10.9 recorded: while the pattern lived in a
     * module-private map, the guard could only see `{model}` and `{id}`, so it scope-checked requests
     * this test then declined and answered 403 to a restricted-scope token where the retained router
     * answers its own 404.
     *
     * @property published the segment exactly as the operation string published it, for diagnostics
     *   and as the comparand for a literal.
     * @property parameter true for a `{name}` or `{name:pattern}` segment.
     * @property parameterPattern the compiled pattern of a `{name:pattern}` segment; `null` for a
     *   literal and for a bare `{name}`, which the grammar leaves total.
     */
    private class PathSegmentMatcher(
        private val published: String,
        private val parameter: Boolean,
        private val parameterPattern: Regex?,
    ) {

        /**
         * True when [requestSegment] -- one segment of a request's prefix-relative path, raw -- is
         * what this segment of the pattern accepts.
         *
         * A literal must be equal. A parameter with a pattern must satisfy the whole of it. A
         * parameter without one accepts any single non-empty segment, which is the [OwnedOperation]
         * grammar's total fallback rather than a case this module's four operations reach -- both of
         * this module's parameters publish a pattern.
         */
        fun matches(requestSegment: String): Boolean = when {
            !parameter -> published == requestSegment
            parameterPattern != null -> parameterPattern.matches(requestSegment)
            else -> requestSegment.isNotEmpty()
        }

        /** The published form, so an operation's diagnostics round-trip to what was published. */
        override fun toString(): String = published
    }

    /** Guards [init] so that at most one context is ever built. Never held during dispatch. */
    private val lifecycleLock = Any()

    /**
     * The active runtime, or `null` until [init] has completed.
     *
     * `@Volatile` is what makes the write inside [lifecycleLock] visible to request threads that
     * never take that lock.
     */
    @Volatile
    private var runtime: ModuleRuntime? = null

    /**
     * `"/bookmark"`: where this module mounts, and the key the host discovers it by.
     *
     * Leading slash, no trailing slash, exactly one segment -- it must equal the route-map key the
     * host dispatches on (`src/metabase/api_routes/routes.clj:182`), because discovery is an
     * equality test against this value and a near-miss produces a "no provider" failure that
     * points nowhere near the typo.
     *
     * Not to be confused with the manifest key compat uses to locate this module's artifact, which
     * is the same name *without* the slash. That is compat's surface and it strips the slash from
     * this value itself; both forms are correct in their own place.
     */
    override val routePrefix: String = ROUTE_PREFIX

    /**
     * The four operations this module serves, each as `"<METHOD> <relative-path-pattern>"`.
     *
     * One entry per endpoint of the retained API namespace -- `:get "/"`, `:post "/:model/:id"`,
     * `:delete "/:model/:id"` and `:put "/ordering"` at lines 37, 48, 64 and 80 of
     * `src/metabase/bookmarks/api.clj`. Membership is what matters; order is not significant, and
     * the order used here is the retained source's so the two read side by side.
     *
     * ### What consumes it, and why the granularity is load-bearing
     *
     * `api.macros/defendpoint` does more than route: an endpoint declaring no `:scope` is wrapped
     * automatically with `ensure-scopes-checked` (`src/metabase/api/macros.clj:654,661`), which
     * stops a narrowly-scoped authorization token reaching an endpoint that never said which scope
     * it needs. None of the four retained endpoints declares a `:scope`, so all four carry that
     * protection today, and the host's `+auth` wrapper does not supply it. A handler mounted
     * without it would silently *lose* a security control -- which AAP §0.2.4 freezes along with
     * the wire format -- so compat's scope guard re-applies it from this list.
     *
     * It re-applies it **per matched operation**. The retained middleware runs only after an
     * operation has matched, so today a scoped token asking for an unknown path under the prefix,
     * or a known path with an unsupported method, falls through to the router's own not-found
     * answer rather than being refused for scope. The guard reproduces that by matching against
     * this list segment-wise and passing anything unmatched straight through to [handle], which is
     * why an entry omitted here is not merely undocumented: its endpoint quietly stops being
     * scope-checked, and an entry that is misspelled turns a legitimate 404 into a 403.
     *
     * Because unmatched requests arrive here rather than being answered by the guard, deciding
     * what happens to them is this module's job. [handle] matches against this same list and
     * *declines* anything it does not own, so the host's routing continues past the module exactly
     * as it continues past a `defendpoint` namespace that matched nothing. That makes this list
     * doubly load-bearing: it is both the scope-check surface and the ownership boundary, and the
     * two cannot drift apart because they are read from one value.
     *
     * ### The parameter patterns are published, not private
     *
     * Both consumers read the list to the SAME depth, and that is the reason the two item entries
     * carry `{model:…}` and `{id:…}` rather than bare `{model}` and `{id}`. The retained router
     * compiles those patterns into the route itself (`inferred-route-regexes`,
     * `src/metabase/api/macros.clj:179-205`), so a request they refuse matches nothing and reaches
     * no per-endpoint middleware. While the patterns lived in a module-private table the guard could
     * only see the parameter names: it scope-checked requests this module then declined, and answered
     * 403 to a restricted-scope token where the retained router answers its own 404 -- measured on
     * both legs and recorded as `PARITY.md` §10.9, which publishing them closed. The
     * `{name:pattern}` form is part of the grammar `ModuleHandler.operations` defines, so this is a
     * module using its own side of that contract rather than reaching across the seam.
     */
    override val operations: List<String> = OPERATIONS

    /**
     * The module's Spring context once [init] has run, or `null` before it -- visible to this
     * module's own tests and to nothing else.
     *
     * `internal`, so it is absent from the module's public surface and unreachable across the
     * seam: no compat type and no retained caller can see it, and it widens no SPI. It exists
     * because two obligations of AAP §0.10.3 are only checkable against the live context -- that
     * all four handler mappings resolve against the *relative* path form, asserted by interrogating
     * the handler mapping directly rather than inferred from a passing request, and that a second
     * [init] builds no second context. A test that had to build its own context to check either
     * would be checking a context this class did not create.
     *
     * Read-only on purpose. A setter would make the runtime replaceable from outside the lifecycle
     * this class owns, which is the one thing [lifecycleLock] exists to prevent.
     */
    internal val applicationContext: ConfigurableApplicationContext?
        get() = runtime?.context

    /**
     * Starts the module: build the context, resolve the dispatcher, publish both. Called once,
     * before the first [handle].
     *
     * ### This method is TOTAL -- it touches no database
     *
     * It opens no JDBC connection, runs no transaction and probes no schema, and neither does
     * anything it calls. That is a hard requirement rather than a preference, because the retained
     * route map reaches compat's entry point from an unconditional top-level definition that is
     * evaluated with no database present: during the release ahead-of-time compilation sweep,
     * before the uberjar-embedded module artifact even exists, and on the
     * `-Dmb.bookmarks.impl=clojure` rollback arm where this handler is never invoked at all. A
     * connection attempt here would turn each of those into a build or boot failure. Exposed's
     * `Database.connect` is lazy by design and belongs to the module's persistence configuration;
     * the `DataSource` this method receives is passed into the context untouched and is first asked
     * for a connection by a served request.
     *
     * Everything else *is* built eagerly, inside the context refresh: the whole object graph, the
     * handler mappings, the message converters, the validator and the exception resolvers. So the
     * first request pays no start-up cost, and a broken bean fails here -- at mount time, naming
     * itself -- rather than mid-request as a 500 on whichever endpoint touched it first.
     *
     * ### Idempotent, and once-only
     *
     * A second call is a no-op that logs at warning level rather than a second context. Calling
     * `init` twice is a host-side contract error, but the damage from quietly honouring it would be
     * severe and hard to attribute: two Boot contexts over one child class loader, two sets of
     * beans, and whichever the last write published serving traffic while the other stayed alive.
     * The message distinguishes a repeat call carrying the same [HostServices] from one carrying a
     * different instance, since the second means a caller genuinely tried to re-point the module.
     *
     * The guard is a plain monitor. No executor, no future, no double-checked locking dance: this
     * runs once per process, so the uncontended cost is irrelevant and the volatile read in
     * [handle] is what keeps dispatch lock-free.
     *
     * ### The thread context class loader is already correct
     *
     * Compat installs the module's child-first loader as the thread context class loader around
     * this call and restores it afterwards, and [BookmarksApplication.start] installs it again
     * around construction and refresh for callers that do not. Neither is assumed here: the loader
     * this method *passes* is taken from this class, which is the one loader guaranteed to be the
     * module's own.
     *
     * @param host the boundary facade and the application-database `DataSource`. Stored, and passed
     *   into the context as a pre-registered singleton; neither member is read here.
     * @throws IllegalStateException if the context refreshes into a state that cannot serve a
     *   request. Reported by [BookmarksApplication.start] for the two start-up invariants it owns,
     *   and by [resolveDispatcherServlet] for the dispatcher this class must hold.
     */
    override fun init(host: HostServices) {
        synchronized(lifecycleLock) {
            val started = runtime
            if (started != null) {
                LOGGER.warn(
                    "ModuleHandler.init was called again for {} and has been ignored; the module was already " +
                        "started and its contract is exactly one init before the first handle. The repeat call " +
                        "carried {} HostServices instance. The running context is unchanged.",
                    ROUTE_PREFIX,
                    if (started.host === host) "the same" else "a DIFFERENT",
                )
                return
            }
            runtime = bootstrap(host)
        }
    }

    /**
     * Answers one request: adapt, dispatch synchronously, carry the result back verbatim.
     *
     * ### Synchronous dispatch, on the calling thread (AAP §0.2.4, §0.7.3)
     *
     * `service` is invoked on the thread the host is already executing, and this method returns on
     * it. No executor, asynchronous servlet, future or thread pool may be introduced between the
     * host's handler and the controller. The reason belongs here rather than in a design note
     * because handing the work to another thread compiles cleanly, throws nothing, and answers
     * *wrongly*: the acting principal is not an argument but thread-local retained state, bound for
     * this request on this thread by the session middleware, and the permission machinery behind
     * the facade reads it from there. On a pooled thread those bindings are absent, so the facade
     * sees the unbound defaults and decides against the wrong principal -- reported as a plausible
     * 403 or, worse, as a success.
     *
     * ### The path arriving here is already prefix-relative (AAP §0.7.4)
     *
     * The host's route map dispatches on the first path segment and rewrites the remainder onto the
     * request before calling the mounted handler (`src/metabase/api/util/handlers.clj:12-25`), so
     * [HostRequest.pathInfo] is `"/"`, `"/card/42"` or `"/ordering"`. It is passed to the request
     * adapter unchanged; nothing here re-prefixes, trims or normalizes it. Handler mappings are
     * written against that same relative form, and getting it wrong is expensive precisely because
     * it is quiet: nothing throws, no mapping reports itself unused, and every endpoint simply
     * answers 404.
     *
     * ### The response is carried, never corrected
     *
     * The status, the headers and the body are whatever [HostServletResponse.toHostResponse]
     * produced. Nothing here adds, removes, renames or rewrites a header; nothing injects a
     * content type; nothing normalizes an empty body into `null` or `null` into an empty body. Each
     * of those would break a frozen part of the wire format:
     *
     *  - The retained fallback labels a body it did not serialize `application/json; charset=utf-8`
     *    unless the body is a string (`src/metabase/server/middleware/misc.clj:36-40`), and this
     *    module answers with bytes -- never a string. So the `text/plain` on the status-only error
     *    bodies has to be set inside the module and has to survive this method untouched.
     *  - `null` and an empty array are different responses. The two 204 paths -- `DELETE` and
     *    `PUT /ordering`, both returning `api/generic-204-no-content`, which is
     *    `{:status 204, :body nil}` (`src/metabase/api/common.clj:310-312`) -- must carry no body at
     *    all, because the frontend client treats a returned entity as a bookmark and would build a
     *    cache tag from it. An empty JSON array, by contrast, is a real two-byte body.
     *
     * ### An unmatched path, method or ROUTE PARAMETER is DECLINED, before the dispatcher is reached
     *
     * Compat's scope guard passes anything matching no published operation straight through to this
     * method, so this module is the one that decides. It decides by matching the request's method
     * and prefix-relative path against [operations] *first* and returning `null` -- compat's
     * "no response, continue routing" -- for anything it does not own. The framework is never
     * asked, which is the point.
     *
     * "Does not own" includes a request whose `{model}` or `{id}` segment the retained route regex
     * would have refused: `POST /bogus/1`, `POST /card/0`, `/card/-1`, `/card/007`, `/card/abc`,
     * `/CARD/1` and `/card/%31` are all declined here, because `defendpoint` compiles those two
     * parameters into the route pattern itself and a non-conforming request matches no route at all.
     * [PathSegmentMatcher] carries the derivation and the two retained sources; the measurement that
     * required it, on both legs, is `backend/bookmarks/PARITY.md` §10.8.
     *
     * Two reasons, and the second is a security one.
     *
     * *Fidelity.* The retained answer is not a status this module could write. A `defendpoint`
     * namespace that matches nothing calls `(respond nil)`
     * (`src/metabase/api/macros.clj:767-775`), and because the host composes handlers with
     * `compojure.core/routes` (`src/metabase/api/util/handlers.clj:65-71`) that `nil` falls through
     * to the next handler and ultimately to the host's own terminal
     * `{:status 404, :body (deferred-tru "API endpoint does not exist.")}`
     * (`src/metabase/api_routes/routes.clj:150-153`) -- after every handler mounted between the
     * two, which in a development build includes `dev.api.routes`. Answering here instead would
     * skip those handlers, hardcode a body the host localizes, and -- for a known path with an
     * unsupported method -- produce a `405` that the retained stack produces nowhere at all, since
     * its dispatch is keyed on the method and a method miss is simply a miss
     * (`src/metabase/api/macros.clj:715-766`).
     *
     * *The methods nobody asked for.* Left to resolve an unmatched request itself, Spring WebMVC
     * also volunteers an answer for `HEAD`, `OPTIONS` and `TRACE`, and `TRACE` echoes the request
     * back to the caller as a `message/http` entity -- request headers included, which here means
     * the host's session cookie and its API-key header. The retained stack answers all three with
     * the same 404 as any other unmatched method. Declining first closes that at the root, for
     * every method at once, rather than by disabling one method and waiting for the next.
     *
     * The matching follows the scope guard's rules -- segment count, a case-normalized method, a
     * trailing slash treated as an extra segment, and each parameter held to the pattern its
     * published segment carries -- and is implemented here rather than borrowed, because the guard's
     * operation type is a compat internal and not one of the eight SPI types this module may name
     * (AAP §0.2.4). Both sides read the same [OPERATIONS] list, patterns included, so they cannot
     * disagree about which requests the module owns.
     *
     * That agreement is what closed `backend/bookmarks/PARITY.md` §10.9, and it is worth knowing what
     * the disagreement cost while it lasted. The patterns used to live in a module-private table, so
     * the guard saw only `{model}` and `{id}`: its match was the wider of the two, it scope-checked
     * requests this method then declined, and a token with restricted `:token-scopes` asking for
     * `POST /bogus/1` was refused for scope (403) where the retained router, having matched no route,
     * never runs `ensure-scopes-checked` at all and answers the host's 404. Publishing the patterns
     * in [OPERATIONS] -- the `{name:pattern}` form `ModuleHandler.operations` defines -- removed the
     * second table rather than adding a second check, so there is no longer a depth at which the two
     * could differ.
     *
     * ### An escaping exception is left to escape
     *
     * The module's own exception handling maps every outcome the endpoints produce. Anything that
     * escapes it escapes this method too, so compat can hand it to the host's Ring error channel.
     * Catching it here to synthesize a 500 would replace the host's error response -- the one the
     * differential parity suite compares against -- with a different one, and would swallow the
     * stack trace that explains it.
     *
     * @param request the inbound request; single-use, and its body is readable once.
     * @return the response exactly as the module produced it, or `null` when the request matches
     *   none of this module's [operations] and the host's routing must continue past it.
     * @throws IllegalStateException if called before [init] for a request this module DOES own.
     *   Deliberately not a lazy initialization: building the context on a request thread would
     *   start the module at an unpredictable moment, under whichever bindings that request happened
     *   to carry. A request the module does not own is declined without consulting the runtime at
     *   all, so an uninitialized module still declines rather than throwing for it -- the ownership
     *   answer does not depend on having started.
     */
    override fun handle(request: HostRequest): HostResponse? {
        if (!owns(request)) {
            return null
        }
        val active = runtime ?: throw IllegalStateException(
            "The bookmarks module received a request for '${request.method} ${request.pathInfo}' before " +
                "ModuleHandler.init was called, so it has no Spring context to dispatch into. The contract is " +
                "exactly one init, completed before the first handle; the module deliberately does not " +
                "initialize itself on a request thread."
        )
        val servletRequest = HostServletRequest(request, active.servletContext)
        val servletResponse = HostServletResponse()
        active.dispatcherServlet.service(servletRequest, servletResponse)
        return servletResponse.toHostResponse()
    }

    /**
     * True when one of this module's published operations serves [request].
     *
     * The ownership test [handle] applies before it dispatches, and the property it must have is
     * equality with the retained route's: this module answers exactly what
     * `(api.macros/ns-handler 'metabase.bookmarks.api)` answers and declines exactly what that
     * handler declines. It reads [OWNED_OPERATIONS], which is [OPERATIONS] parsed once at class
     * initialization -- each parameter's pattern compiled from the published segment that carries it
     * -- so the answer costs four comparisons of pre-split segments plus, for a request that reaches
     * the item path, one pre-compiled regex match per parameter.
     *
     * A linear scan over four entries, deliberately: a map keyed by method would still need the
     * segment-wise comparison for the two `{model}/{id}` patterns, and a routing table for four
     * operations is machinery whose only effect would be to hide the rules.
     */
    private fun owns(request: HostRequest): Boolean =
        OWNED_OPERATIONS.any { operation -> operation.matches(request.method, request.pathInfo) }

    /**
     * Describes this module's three paths and four operations as an OpenAPI fragment.
     *
     * ### Total, and independent of [init]
     *
     * Answered from static descriptors, so it needs no context, no database and no [HostServices],
     * and it is safe to call repeatedly, concurrently, and before the module has ever been
     * initialized. That is not defensive: the host's documentation protocol is extended to `Object`
     * with a throw (`src/metabase/api/open_api.clj:27-31`) and the root document generator walks
     * *every* handler in the route map, so a handler that could not answer would not merely omit
     * its own paths -- it would make `GET /api/docs/openapi.json` throw and break the blocking
     * `generate-openapi` and `lint-openapi` scripts for the whole repository. Generation runs from
     * `clojure -M:run:ee generate-openapi-spec`, in a process that has served no request.
     *
     * ### `paths` is the only top-level key
     *
     * The descriptors' `contribution` is returned as it stands and is *not* wrapped again. Two
     * consequences make that the right shape rather than a convenience. It matches what the
     * retained generator produces for this namespace, whose schemas are all inline, so its
     * `components` branch is empty. And the host merges every handler's fragment into a sorted map
     * (`src/metabase/api/util/handlers.clj:27-38`), which requires the contributed root keys to be
     * mutually comparable -- one key trivially is.
     *
     * ### Plain data, plain string keys
     *
     * A nested tree of maps, lists, strings, numbers and booleans, with `String` keys throughout.
     * Nothing here converts a key or a value into a retained-runtime representation: which keys and
     * which *values* become keywords on the host's side is compat's concern, its conversion is
     * position-aware, and a module that pre-converted anything would corrupt it.
     *
     * @param prefix the fully concatenated mount point, `"/api/bookmark"` in production -- the
     *   generator accumulates prefixes as it descends the route map. Passed straight through so the
     *   documented paths are built from where the module is actually mounted; a hard-coded prefix
     *   here would describe endpoints at an address that does not exist, and would lint cleanly
     *   while doing it.
     * @return the fragment for this module's operations: three paths, four operations, and the four
     *   unchanged operation identifiers `get-api-bookmark`, `put-api-bookmark-ordering`,
     *   `post-api-bookmark-model-id` and `delete-api-bookmark-model-id`.
     */
    override fun openApiSpec(prefix: String): Map<String, Any?> = OpenApiDescriptors.contribution(prefix)

    /**
     * Builds the context and the runtime holder, or leaves nothing behind.
     *
     * The context is closed on a post-refresh failure because the caller never receives a handle to
     * it: [init] rethrows, [runtime] stays `null`, and a refreshed-but-unreachable context would
     * otherwise keep its beans and its class loader alive for the life of the process. This is the
     * only place this class closes a context, and it is not a shutdown path -- a *usable* context's
     * lifetime is the host process's lifetime, the SPI has no shutdown member to close it from, and
     * the bootstrap deliberately registers no shutdown hook so that nothing this module owns can
     * close it at a moment the host did not choose.
     *
     * A close that itself fails is logged and dropped, so a secondary fault cannot mask the primary
     * diagnostic.
     */
    private fun bootstrap(host: HostServices): ModuleRuntime {
        val moduleLoader = moduleClassLoader()
        LOGGER.info(
            "Starting the bookmarks module for prefix {} with class loader {}.",
            ROUTE_PREFIX,
            moduleLoader,
        )
        val context = BookmarksApplication.start(host, moduleLoader)
        return runCatching { runtimeFrom(host, context) }
            .onSuccess {
                LOGGER.info("The bookmarks module is ready to serve {} operation(s).", OPERATIONS.size)
            }
            .getOrElse { failure ->
                runCatching { context.close() }.onFailure { closeFailure ->
                    LOGGER.warn(
                        "The bookmarks module context could not be closed after a failed start; the original " +
                            "failure follows.",
                        closeFailure,
                    )
                }
                throw failure
            }
    }

    /**
     * Assembles the runtime holder from a refreshed context: one dispatcher lookup, one servlet
     * context read, both verified.
     *
     * Separated from [bootstrap] so that everything which can fail *after* a successful refresh is
     * in one expression, which is what lets that method close the context on any of those failures
     * without repeating itself.
     */
    private fun runtimeFrom(host: HostServices, context: ConfigurableApplicationContext): ModuleRuntime {
        val dispatcherServlet = resolveDispatcherServlet(context)
        return ModuleRuntime(host, context, dispatcherServlet, servletContextOf(dispatcherServlet))
    }

    /**
     * Resolves the one `DispatcherServlet` this module dispatches into, and proves it is usable.
     *
     * Resolved once, here, rather than per request: a bean lookup on the request path would add
     * work to every request to answer a question whose answer cannot change.
     *
     * Both conditions are checked even though [BookmarksApplication] verifies them as its own
     * start-up invariants, because this is the class that dereferences the result -- and the failure
     * this guards against is the single most likely obscure one in the design. In a real container,
     * `addServlet` plus a non-negative load-on-startup is what calls `Servlet.init`; a stub context
     * does not, and Boot's default load-on-startup is negative, so the initialization is performed
     * in exactly one place and a regression there would leave a `DispatcherServlet` with no handler
     * mappings, no message converters and no exception resolvers. That servlet does not fail at
     * start-up: it answers the first real request with a 404 or a 500 and sends the reader looking
     * at the controller. Failing loudly at mount time, naming the servlet and the reason, is worth
     * the duplicated check.
     */
    private fun resolveDispatcherServlet(context: ConfigurableApplicationContext): DispatcherServlet {
        val servlets = context.getBeansOfType(DispatcherServlet::class.java)
        val sole = servlets.entries.singleOrNull()
            ?: throw IllegalStateException(
                "The bookmarks module context defines ${servlets.size} DispatcherServlet bean(s) " +
                    "(${servlets.keys.sorted().joinToString().ifEmpty { "none" }}); exactly one must be defined, " +
                    "or nothing can route an /api/bookmark request. This is a wiring fault in " +
                    "backend/bookmarks, not a request-time error."
            )
        if (sole.value.servletConfig == null) {
            throw IllegalStateException(
                "The bookmarks module's DispatcherServlet bean '${sole.key}' has no ServletConfig, so " +
                    "Servlet.init was never called on it. It would answer the first request with no handler " +
                    "mappings, no message converters and no exception resolvers. This is a wiring fault in " +
                    "backend/bookmarks, not a request-time error."
            )
        }
        return sole.value
    }

    /**
     * The servlet context the dispatcher was initialized against, taken from its own
     * `ServletConfig`.
     *
     * Read from the servlet rather than from the application context so that the request adapter is
     * built against exactly the context the handler was registered in -- the two are the same
     * object in a correctly started module, and taking the one the servlet itself reports is what
     * makes that a fact rather than an assumption. [resolveDispatcherServlet] has already rejected a
     * missing `ServletConfig` with a diagnostic, so the failure here is only reachable if a
     * configuration reported one without a context; it is still reported rather than allowed to
     * surface as a null-pointer exception on the first request.
     */
    private fun servletContextOf(dispatcherServlet: DispatcherServlet): ServletContext =
        dispatcherServlet.servletConfig?.servletContext
            ?: throw IllegalStateException(
                "The bookmarks module's DispatcherServlet reports no ServletContext, so no request adapter can " +
                    "be built for it. This is a wiring fault in backend/bookmarks, not a request-time error."
            )

    /**
     * This module's own class loader.
     *
     * This class is loaded *by* the child-first module loader -- the service loader that constructed
     * it was given that loader -- so its own loader *is* the module loader, with no lookup and no
     * reference to a host-adapter internal, which the seam forbids naming from here in any case.
     * Under a Gradle unit-test run the same expression yields the ordinary test loader, which is
     * the correct answer there for the same reason.
     *
     * Deliberately never the thread context class loader: a host request thread arrives carrying
     * the **parent** loader, so reading it here would build a context that cannot see its own
     * resources -- and would do it intermittently, depending on which thread called.
     *
     * The fallback covers only the specified case of a class defined by the bootstrap loader, for
     * which `getClassLoader()` returns `null`.
     */
    private fun moduleClassLoader(): ClassLoader =
        BookmarksModule::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

    private companion object {

        /**
         * The mount point and discovery key, as a compile-time constant so the value discovery
         * compares against cannot be computed.
         */
        const val ROUTE_PREFIX: String = "/bookmark"

        /**
         * The shortest a variable segment can be: the two delimiters, as in `{}`.
         *
         * A shorter one is unclosed, which is a different fault with its own message; `{}` itself is
         * closed and is rejected one step later, for naming no parameter.
         */
        const val MINIMUM_VARIABLE_LENGTH: Int = 2

        /**
         * The `{id}` parameter's published pattern: a positive decimal integer, no sign and no
         * leading zero.
         *
         * `ms/PositiveInt` -- the schema both item routes declare for `:id`
         * (`src/metabase/bookmarks/api.clj:50-52`, `:66-68`) -- carries an explicit
         * `:api/regex #"[1-9]\d*"` (`src/metabase/util/malli/schema.clj:138-146`), and an explicit
         * `:api/regex` is what `->matching-regex` returns in preference to anything it would derive
         * (`src/metabase/api/common/internal.clj:42-46`). This is that regex, with `\d` written as
         * `[0-9]` so it cannot depend on a Unicode-digit interpretation the JVM regex engine applies
         * and the retained one does not.
         *
         * What it admits is as much part of the contract as what it declines: a digit string longer
         * than `Long` can hold matches the route on BOTH sides, and both then refuse it with the same
         * 400 validation envelope -- the retained decoder leaves an unparseable value for
         * `[:int {:min 1}]` to reject, and `web/BookmarkController.validatedTargetOf` reproduces that.
         * That case is measured on both legs in `BookmarkDifferentialResponseTest` and recorded in
         * `backend/bookmarks/PARITY.md` §9; it is the reason the controller's own `{id}` validation is
         * live code rather than a defence against something that cannot arrive.
         */
        const val ROUTE_ID_PATTERN: String = "[1-9][0-9]*"

        /**
         * The `{model}` parameter's published pattern: exactly the five bookmark target kinds.
         *
         * `Models` is `[:enum "card" "dashboard" "collection" "document" "exploration"]`
         * (`src/metabase/bookmarks/api.clj:14-17`), and `->matching-regex` turns an `:enum` into its
         * children joined by `|` (`src/metabase/api/common/internal.clj:54-58`) --
         * `card|dashboard|collection|document|exploration`.
         *
         * Built from [BookmarkTargets.WIRE_NAMES], which is itself derived from `TargetKind`'s
         * members, so the five strings are not restated here: a sixth target kind extends this
         * pattern by extending that enum, and cannot be half-added by editing one place. The names
         * are joined UNESCAPED, exactly as the retained inference joins them, and [require] pins the
         * assumption that makes that safe -- a wire name carrying a regex metacharacter, a brace or
         * whitespace would either mean two different patterns or not survive the published operation
         * grammar at all, so it fails loudly at class initialization rather than diverging silently.
         */
        val ROUTE_MODEL_PATTERN: String = run {
            val wireNames = BookmarkTargets.WIRE_NAMES
            require(wireNames.isNotEmpty() && wireNames.all { name -> name.all { it in 'a'..'z' } }) {
                "The bookmark wire vocabulary is $wireNames, and a name outside [a-z]+ cannot be turned " +
                    "into a route pattern here without diverging from the retained route regex: " +
                    "`->matching-regex` joins an :enum's children UNESCAPED " +
                    "(src/metabase/api/common/internal.clj:54-58), so a regex metacharacter in a wire " +
                    "name would mean one pattern there and another here. Add the escaping rule to both " +
                    "sides, or keep the vocabulary alphabetic."
            }
            wireNames.joinToString(separator = "|")
        }

        /**
         * The relative path of both item operations, parameters and patterns included.
         *
         * Written once because `POST` and `DELETE` serve the same path
         * (`src/metabase/bookmarks/api.clj:48`, `:64`): two copies could be edited apart, and the two
         * operations would then own different sets of requests while claiming to share a path.
         */
        val ITEM_PATH: String = "/{model:$ROUTE_MODEL_PATTERN}/{id:$ROUTE_ID_PATTERN}"

        /**
         * The published operation set, in the order the retained namespace declares its endpoints.
         *
         * A companion `val` so one immutable list is shared by every instance and is fully
         * constructed before any instance exists -- which is what makes [operations] readable on a
         * freshly constructed, uninitialized provider.
         *
         * The two item entries publish their parameters' patterns in the `{name:pattern}` form
         * `ModuleHandler.operations` defines, because the retained router compiles those patterns
         * INTO the route and both consumers of this list have to hold requests to them: compat's
         * scope guard, so it scope-checks no more than the retained route matched, and this module's
         * own ownership test, so it declines exactly what that route declines. Neither reads a
         * pattern from anywhere else, which is what keeps them from disagreeing.
         */
        val OPERATIONS: List<String> = listOf(
            "GET /",
            "POST $ITEM_PATH",
            "DELETE $ITEM_PATH",
            "PUT /ordering",
        )

        /**
         * [OPERATIONS], parsed for matching, once.
         *
         * Derived from the published list rather than written a second time, so the set of requests
         * the module *owns* is the set it *declares* by construction -- there is no second literal
         * to keep in step. Parsed at class initialization: a malformed entry fails when this class
         * loads, with the offending string in the message, instead of turning into a 404 on a real
         * endpoint at run time.
         */
        val OWNED_OPERATIONS: List<OwnedOperation> = OPERATIONS.map(OwnedOperation::parse)

        /**
         * The module's logger.
         *
         * SLF4J only, and no logging backend anywhere in this module: `org.slf4j.**` delegates
         * parent-first, so these records reach the host's own logging provider and appear in its
         * output rather than in a second, private one.
         */
        val LOGGER: Logger = LoggerFactory.getLogger(BookmarksModule::class.java)
    }
}
