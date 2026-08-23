/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf; enterprise-standard best
 * practice applies in their place. The binding constraints are the plan's own, and each one shapes
 * something concrete here:
 *
 *   - The one-seam rule (AAP §0.2.4). Exactly one interop-facade type is named in this file —
 *     `HostRequest` — and no retained-runtime type is named at all, in code, in a signature, or in
 *     a string literal. Both halves are checked on compiled bytecode rather than on imports, so a
 *     fully-qualified reference, a type used only as a local and a type that appears only in a
 *     method descriptor are all caught alike.
 *   - Synchronous dispatch only (AAP §0.7.3). No executor, thread, future or timer appears below,
 *     and every asynchronous member refuses. The acting principal lives in thread-local retained
 *     state bound per request by the session middleware
 *     (`src/metabase/server/middleware/session.clj:385`), so a thread hop would silently lose it —
 *     the worst failure mode a permission check has, because it produces a wrong answer rather
 *     than an error.
 *   - Nothing is logged, and there is no logger. The `cookie` and `x-api-key` headers and the
 *     whole request body pass through this object; no diagnostic is worth writing either to a log.
 */
package metabase.bookmarks.servlet

import jakarta.servlet.AsyncContext
import jakarta.servlet.DispatcherType
import jakarta.servlet.ReadListener
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.ServletConnection
import jakarta.servlet.ServletContext
import jakarta.servlet.ServletException
import jakarta.servlet.ServletInputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpSession
import jakarta.servlet.http.HttpUpgradeHandler
import jakarta.servlet.http.Part
import metabase.compat.HostRequest
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.UnsupportedEncodingException
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.StandardCharsets
import java.nio.charset.UnsupportedCharsetException
import java.security.Principal
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Collections
import java.util.Enumeration
import java.util.Locale

/**
 * The [HttpServletRequest] the ported `bookmarks` module hands to Spring's `DispatcherServlet`,
 * adapting the Java-neutral [HostRequest] that crossed the interop seam.
 *
 * ## Why this class exists
 *
 * The module runs a real, container-free Spring Boot application and is dispatched by calling
 * `DispatcherServlet.service(request, response)` directly, on the caller's thread, from inside the
 * retained Ring stack (AAP §0.4.4). No container ever builds a request object, so this class is it.
 * Together with [HostServletResponse] it is the code AAP §0.4.5 calls the highest-risk new work in
 * the plan: it has no retained counterpart to diff against, and a partial `HttpServletRequest`
 * fails in ways Spring reports obscurely.
 *
 * Three independently verified facts about the request that arrives drive nearly every decision
 * below, and all three are easy to get wrong from first principles.
 *
 * ### 1. The path is already prefix-relative
 *
 * The retained route map dispatches on the first path segment and rewrites the remainder before it
 * calls the mounted handler: `split-path` returns `[prefix rest]`, or `[path "/"]` when there is no
 * second slash, and `-route-map-handler` then associates that remainder onto the request as its
 * path info (`src/metabase/api/util/handlers.clj:12-25`). So for a module mounted at
 * `/api/bookmark` the values that reach [HostRequest.pathInfo] are `"/"`, `"/ordering"` and
 * `"/card/42"` — never empty, never carrying the prefix. See [getRequestURI] for the path model
 * built on that and why getting it wrong costs every endpoint a clean 404 (AAP §0.7.4).
 *
 * ### 2. The body has already been parsed once, and re-serialized
 *
 * `wrap-json-body` sits in the outer middleware stack, outside the route map
 * (`src/metabase/server/handler.clj:90`), and for a JSON content type it *replaces* the Ring body
 * with a parsed map (`src/metabase/server/middleware/json.clj:93-103`). The stream that reaches
 * this class is therefore the seam's re-serialization of that map, whose byte length has no reason
 * to equal any inbound `content-length`. The consequence is severe and asymmetric: a wrong path
 * model produces four 404s that a test catches immediately, whereas a wrong content length makes
 * Spring's message converter truncate the body or block waiting for bytes that never arrive — a
 * hang, not a failure. Every length this class reports is therefore derived from the buffered body
 * and from nothing else. See [getContentLength] and [buildHeaderView].
 *
 * ### 3. Header names arrive lower-cased, and Spring asks in canonical case
 *
 * The retained middleware reads `(get headers "content-type")` in lower case
 * (`src/metabase/server/middleware/json.clj:95`), which is the host's convention, and
 * [HostRequest.headers] carries it through unchanged. Spring asks for `Content-Type`, `Accept` and
 * friends in canonical case. Every header lookup here is therefore case-insensitive, while
 * [getHeaderNames] reports the names exactly as they arrived so nothing downstream sees a
 * fabricated casing.
 *
 * ## What this class does, and what it refuses
 *
 * It exposes transport facts and refuses everything else. **Nothing here makes a security
 * decision**: identity and authorization belong to the host boundary the module reaches through
 * the facade (AAP §0.9.2), so [getUserPrincipal], [getRemoteUser] and [isUserInRole] answer
 * "nothing known" and [authenticate], [login] and [logout] refuse outright.
 *
 * Where the servlet specification defines a value for "nothing here" — no cookies, no session
 * without creation, no path translation, no request dispatcher — that value is returned and the
 * reason is on the member. Where a plausible-looking value would instead hide a misconfiguration,
 * the member throws the type the specification prescribes for that condition, naming this class,
 * the member and the reason. Nothing below returns a plausible wrong answer, and nothing is left
 * unimplemented.
 *
 * One default is deliberately *not* overridden. `getHttpServletMapping()` is a default method of
 * the interface reporting a null `MappingMatch`, and Spring's request-path parsing consults
 * `getServletPath()` only when that match is `PATH`; leaving the default in place is therefore what
 * makes the framework's lookup path exactly [getRequestURI], which is the path model this class
 * presents. `newPushBuilder()` is likewise left at its default `null`: this module serves no push
 * and the member is deprecated in Servlet 6.1.
 *
 * ## Threading and lifecycle
 *
 * **One instance per request, confined to the thread that created it.** The module handler builds
 * one alongside its response adapter and dispatches synchronously into `service(...)` on the thread
 * the retained session middleware already bound. That is a design invariant of the port rather than
 * an optimization — it follows directly from AAP §0.7.3's synchronous-only rule, which exists
 * because the acting principal is thread-local retained state — and it is why there is no
 * synchronization here, no cache, no shared instance and no static mutable state. The only static
 * members are immutable constants and immutable, thread-safe date formatters.
 *
 * The body is buffered exactly once, in the constructor, and never re-read. Buffering is what lets
 * a form-encoded body contribute parameters while [getInputStream] still yields the complete body
 * afterwards.
 *
 * @param hostRequest the request that crossed the seam. Read once, at construction; nothing here
 *   retains its stream or mutates its maps.
 * @param servletContext the context this request belongs to, returned by [getServletContext] and
 *   never `null`. In production the module handler supplies the context the registered
 *   `DispatcherServlet` was initialized against, which is the module's [StubServletContext]; a unit
 *   test constructs one directly, which is what makes this class exercisable with no container and
 *   no database.
 */
// One rule is suppressed, by name and for one reason: `HttpServletRequest` plus `ServletRequest`
// declare seventy-odd members and every one of them is answered here, so a member-count threshold
// measures the servlet API rather than this class. Splitting the class would not reduce the count,
// only hide it behind delegation the interface still requires here. Nothing else is suppressed —
// the seam checks, the compiler warnings and every other analysis rule run against this file
// unmodified.
@Suppress("TooManyFunctions")
class HostServletRequest(
    private val hostRequest: HostRequest,
    private val servletContext: ServletContext,
) : HttpServletRequest {

    // -----------------------------------------------------------------------------------
    // Immutable state, established once at construction
    //
    // Declaration order is initialization order: the body is buffered before the header
    // view is built, because the view needs the buffered length.
    // -----------------------------------------------------------------------------------

    /**
     * The complete request body, buffered exactly once.
     *
     * Read to end of stream here and never again, which is the whole of the read-once contract
     * [HostRequest.body] states. The stream is deliberately **not** closed: its lifetime is the
     * lifetime of the underlying host request, which outlives this dispatch, and the seam's own
     * contract reserves closing it to the host on the grounds that a module closing it risks
     * breaking the host's handling of the same request. Nothing leaks by deferring it — the host
     * owns the stream and closes it — whereas closing it here could reach outside the module, so
     * the collaborator's documented contract wins.
     *
     * An `IOException` while reading propagates out of the constructor rather than being swallowed
     * into an empty body: a request whose entity cannot be read must not be served as though it had
     * arrived empty, and the seam hands the failure to the host's error channel.
     *
     * A `ByteArray` cannot exceed `Int.MAX_VALUE` elements, so [getContentLength] never has to
     * report the specification's "unknown" sentinel for a length that overflows.
     */
    private val bodyBytes: ByteArray = hostRequest.body.readBytes()

    /**
     * Every request header, keyed by lower-cased name, in arrival order.
     *
     * The key makes [getHeader], [getHeaders], [getIntHeader] and [getDateHeader]
     * case-insensitive as HTTP requires, while [HeaderField.name] keeps the arriving spelling for
     * [getHeaderNames]. `content-length`, and only `content-length`, has its value replaced with
     * the buffered length — see [buildHeaderView] for why overriding [getContentLength] alone is
     * not enough.
     */
    private val headerFields: Map<String, HeaderField> = buildHeaderView(hostRequest.headers, bodyBytes.size)

    /** The raw `content-type` header value, or `null` when the request carried none. */
    private val contentTypeHeader: String? = headerFields[CONTENT_TYPE_KEY]?.values?.firstOrNull()

    /**
     * A stable identifier for this request, reported by [getRequestId] and by the connection this
     * request is attributed to.
     *
     * Derived from the instance's identity hash rather than from a counter, because a counter would
     * be static mutable state and this class holds none. It is stable for the lifetime of the
     * instance and distinct among live instances, which is exactly what the specification asks of a
     * request identifier.
     */
    private val requestIdentifier: String = REQUEST_ID_PREFIX + Integer.toHexString(System.identityHashCode(this))

    /**
     * The connection this request is attributed to.
     *
     * There is no socket: dispatch is an in-process call on the caller's thread, so this describes
     * that call honestly rather than inventing a network peer. See [getServletConnection].
     */
    private val connection: ServletConnection = InProcessConnection(requestIdentifier)

    /** Request attributes. See [setAttribute] for why a real, mutable map here is mandatory. */
    private val attributes = LinkedHashMap<String, Any>()

    // -----------------------------------------------------------------------------------
    // The three pieces of specification-mutable state
    // -----------------------------------------------------------------------------------

    /**
     * The request character encoding: the `charset` parameter of the content type when it carries
     * one, otherwise `UTF-8`.
     *
     * The `UTF-8` default is a deliberate, documented departure from the specification's "return
     * `null` when the request does not specify one", and it is exact parity rather than a guess: the
     * retained middleware decodes the body with `(or (req/character-encoding req) "UTF-8")`
     * (`src/metabase/server/middleware/json.clj:97`), and the build fixes `-Dfile.encoding=UTF-8`
     * for every JVM in this tree. Reporting `null` here would leave the decoding charset to
     * whichever collaborator asked first.
     *
     * Mutable because [setCharacterEncoding] must be able to change it. Per the specification the
     * change only affects a subsequent read, and both the reader and the parameter map are memoized
     * on first access, so a call after either has been materialized has no effect on it.
     */
    private var characterEncoding: String = charsetParameterOf(contentTypeHeader) ?: DEFAULT_CHARACTER_ENCODING

    /** Which of the two mutually exclusive body accessors has been used. See [getInputStream]. */
    private var bodyAccess: BodyAccess = BodyAccess.UNREAD

    /** The memoized stream; non-null once [getInputStream] has been called. */
    private var servletInputStream: ServletInputStream? = null

    /** The memoized reader; non-null once [getReader] has been called. */
    private var bodyReader: BufferedReader? = null

    // -----------------------------------------------------------------------------------
    // Lazily derived state
    //
    // `LazyThreadSafetyMode.NONE` throughout: the instance is thread-confined, so the
    // default mode's synchronization would buy nothing and would contradict the
    // no-synchronization invariant above.
    // -----------------------------------------------------------------------------------

    /**
     * The request parameters, name to values in arrival order. See [getParameter] for the parsing
     * rules and for why the body contributes only when it is form-encoded.
     */
    private val parameters: Map<String, List<String>> by lazy(LazyThreadSafetyMode.NONE) { parseParameters() }

    /**
     * The locales the caller accepts, most preferred first, or a single-element list holding
     * [FALLBACK_LOCALE] when the request expressed no usable preference. Never empty, because
     * [getLocale] must not return `null`.
     */
    private val acceptedLocales: List<Locale> by lazy(LazyThreadSafetyMode.NONE) { parseAcceptedLocales() }

    /** One recorded header: the name as it arrived, and every value in arrival order. */
    private class HeaderField(val name: String, val values: List<String>)

    /** Which body accessor has been handed out; the specification allows at most one. */
    private enum class BodyAccess { UNREAD, STREAM, READER }

    // ===================================================================================
    // The path model
    //
    // Spring's `RequestMappingHandlerMapping`, with the default `PathPatternParser`,
    // derives its lookup path from the request URI minus the context path. The model
    // presented here is therefore "a servlet mapped at /* in the root context", which
    // makes that lookup path exactly the prefix-relative path the seam delivered — so the
    // controller's mappings are written as "/", "/{model}/{id}" and "/ordering", never as
    // "/api/bookmark/...". This is the expensive thing to get wrong, because it does not
    // fail loudly: nothing throws, no mapping reports itself unused, and all four
    // endpoints simply answer 404 (AAP §0.7.4).
    // ===================================================================================

    /**
     * The HTTP method, exactly as it arrived.
     *
     * [HostRequest.method] is already upper-cased at the seam, so it is passed through
     * unchanged. An unexpected verb is passed through too, not normalized and not rejected: what
     * an unsupported method under this prefix should answer is the module's decision to make
     * through its own dispatch, and pre-empting it here would change observable behaviour for
     * exactly the callers the plan's unmatched-method parity rows exist to measure.
     */
    override fun getMethod(): String = hostRequest.method

    /**
     * The empty string — the root context, deliberately not `"/"`.
     *
     * Shares the one constant with [StubServletContext.CONTEXT_PATH] rather than restating it, so
     * the request and the context it belongs to cannot disagree. Spring subtracts this from
     * [getRequestURI] to obtain the path it matches against, and a `"/"` here would silently strip
     * the leading slash from every lookup path.
     */
    override fun getContextPath(): String = StubServletContext.CONTEXT_PATH

    /**
     * The empty string: a path-wildcard mapping, one covering the whole context, contributes no
     * servlet path.
     *
     * Consistent with the model above rather than load-bearing on its own. Spring consults it only
     * when `getHttpServletMapping().getMappingMatch()` is `PATH`, and the interface default this
     * class keeps reports no match at all, so the lookup path is [getRequestURI] whole.
     */
    override fun getServletPath(): String = SERVLET_PATH

    /**
     * The request path, relative to the prefix the module is mounted at: `"/"`, `"/ordering"` or
     * `"/card/42"`.
     *
     * Passed through from [HostRequest.pathInfo] verbatim — the retained route map has already
     * rewritten it (`src/metabase/api/util/handlers.clj:18-25`) — and it is what a path-wildcard
     * mapping reports.
     */
    override fun getPathInfo(): String = hostRequest.pathInfo

    /**
     * The same prefix-relative path as [getPathInfo], **raw and still percent-encoded**.
     *
     * The encoding is the point. The retained implementation does not decode the URI either: it
     * decodes route parameters itself, after matching, with `decode-route-params`
     * (`src/metabase/api/macros.clj:742-743`). Handing Spring the encoded form lets its own path
     * matching and `@PathVariable` binding do the decoding at the same stage, on the same input.
     * Pre-decoding here would change what the path means — a `%2F` inside an id would become a
     * segment separator and match a different mapping, or none.
     */
    override fun getRequestURI(): String = hostRequest.pathInfo

    /**
     * The request URL, reconstructed without the query string, as the specification requires.
     *
     * **Known and deliberate limitation:** it cannot include the `/api/bookmark` prefix. The
     * retained route map strips the prefix before the module sees the request and [HostRequest]
     * carries no full-URI member, so the prefix is not available to reconstruct from. That is
     * harmless here and was checked rather than assumed: none of the four endpoints constructs a
     * self-URL (`src/metabase/bookmarks/api.clj:37,48,64,80`) and no response carries a `Location`
     * header. The port is omitted whenever it is not a positive non-default value — which it never
     * is, because nothing binds one (see [getServerPort]) — so the result is always a
     * syntactically valid absolute URI, which is what any collaborator parsing it needs.
     */
    override fun getRequestURL(): StringBuffer {
        val url = StringBuffer(SCHEME).append(SCHEME_SEPARATOR).append(getServerName())
        val port = getServerPort()
        if (port > 0 && port != DEFAULT_HTTP_PORT) {
            url.append(PORT_SEPARATOR).append(port)
        }
        return url.append(getRequestURI())
    }

    /**
     * The raw, still-encoded query string, or `null` when the request carried none.
     *
     * `null` and `""` are distinct at the seam and stay distinct here: `null` means there was no
     * `?` at all, `""` means there was one with nothing after it. Spring relies on that
     * distinction — it treats a `null` query string as "no parameters to consider" on a form POST.
     */
    override fun getQueryString(): String? = hostRequest.queryString

    /** No path is translated to a filesystem location, so `null`, as the specification defines. */
    override fun getPathTranslated(): String? = null

    /** Always [DispatcherType.REQUEST]: this is an original request, never an include, forward or error. */
    override fun getDispatcherType(): DispatcherType = DispatcherType.REQUEST

    // ===================================================================================
    // Headers — case-insensitive lookup, arrival casing on enumeration
    // ===================================================================================

    /**
     * The first value of the named header, or `null` when it is absent. Case-insensitive.
     *
     * A `null` name is treated as absent rather than throwing: the specification gives the member
     * no null contract, and a lookup that cannot match anything has an unambiguous answer.
     */
    override fun getHeader(name: String?): String? = fieldFor(name)?.values?.firstOrNull()

    /**
     * Every value of the named header, in arrival order.
     *
     * Returns an **empty enumeration** for an absent header, never `null`: the specification is
     * explicit that this member returns an empty enumeration when the request has no header of that
     * name, and a `null` here would be a `NullPointerException` inside whichever collaborator
     * iterated it.
     */
    override fun getHeaders(name: String?): Enumeration<String> =
        Collections.enumeration(fieldFor(name)?.values ?: emptyList())

    /**
     * Every header name, spelled as it arrived.
     *
     * Deliberately not the lower-cased lookup keys. The seam delivers lower-cased names, so that is
     * what a caller sees, and nothing downstream is shown a casing this class invented.
     */
    override fun getHeaderNames(): Enumeration<String> =
        Collections.enumeration(headerFields.values.map { it.name })

    /**
     * The named header as an `Int`, or `-1` when it is absent.
     *
     * Throws `NumberFormatException` on a value that is not an integer, exactly as the
     * specification requires — the caller asked for a number and the request did not supply one,
     * and quietly answering `-1` would make a malformed header indistinguishable from a missing
     * one.
     */
    override fun getIntHeader(name: String?): Int = getHeader(name)?.toInt() ?: HEADER_ABSENT

    /**
     * The named header as milliseconds since the epoch, or `-1` when it is absent.
     *
     * Accepts all three date formats the specification obliges a container to understand — RFC 1123,
     * the obsolete RFC 850/1036 form and the ANSI C `asctime` form — and throws
     * `IllegalArgumentException` on a value that is none of them, as the specification requires.
     * See [parseHttpDate].
     */
    override fun getDateHeader(name: String?): Long {
        val value = getHeader(name) ?: return HEADER_ABSENT.toLong()
        return parseHttpDate(name, value)
    }

    // ===================================================================================
    // Content type, character encoding and content length
    // ===================================================================================

    /** The raw `content-type` header value, or `null` when the request carried none. */
    override fun getContentType(): String? = contentTypeHeader

    /**
     * The request character encoding: the content type's `charset` parameter when it carries one,
     * otherwise `UTF-8`. Never `null` — see [characterEncoding] for the parity reasoning.
     */
    override fun getCharacterEncoding(): String = characterEncoding

    /**
     * Overrides the character encoding used to decode the body.
     *
     * Validates the name eagerly and throws `UnsupportedEncodingException` when this JVM cannot
     * provide that charset, which is the specification's contract and is strictly more useful than
     * deferring the failure to [getReader]. A `null` or blank argument resets the encoding to the
     * `UTF-8` default, matching how the module's servlet context treats the same argument.
     *
     * Per the specification the new value affects only a subsequent read. Both [getReader] and the
     * parameter map are memoized on first access, so a call made after either has been materialized
     * changes this field without changing them; that is the specification's "has no effect", made
     * explicit.
     */
    @Throws(UnsupportedEncodingException::class)
    override fun setCharacterEncoding(encoding: String?) {
        val resolved = encoding?.takeIf { it.isNotBlank() } ?: DEFAULT_CHARACTER_ENCODING
        requireSupportedCharset(resolved)
        characterEncoding = resolved
    }

    /**
     * The `Charset`-typed overload of [setCharacterEncoding], added in Servlet 6.1.
     *
     * A `Charset` instance is by construction supported, so no validation is possible or needed; a
     * `null` argument resets to the default exactly as the `String` overload does.
     */
    override fun setCharacterEncoding(charset: Charset?) {
        characterEncoding = charset?.name() ?: DEFAULT_CHARACTER_ENCODING
    }

    /**
     * The length of the buffered body in bytes — and **never** an inbound `content-length`.
     *
     * The stream that reached this class is the seam's re-serialization of an already-parsed body
     * (`src/metabase/server/handler.clj:90`, `src/metabase/server/middleware/json.clj:93-103`), so
     * an inbound length describes different bytes. Reporting one would make Spring's message
     * converter truncate the body or block for bytes that never arrive. A `ByteArray` cannot exceed
     * `Int.MAX_VALUE`, so this is always an exact length and never the "unknown" sentinel.
     */
    override fun getContentLength(): Int = bodyBytes.size

    /** The buffered length again, as a `Long`. Same authority, same reasoning, as [getContentLength]. */
    override fun getContentLengthLong(): Long = bodyBytes.size.toLong()


    // ===================================================================================
    // The body
    //
    // The specification allows exactly one of the two accessors per request: whichever is
    // called second throws `IllegalStateException`, and repeated calls to the same one
    // return the same object. Both read the single buffer established at construction, so
    // neither consumes anything the other needed.
    // ===================================================================================

    /**
     * The buffered body as a [ServletInputStream].
     *
     * Repeated calls return the same instance; a call after [getReader] throws
     * `IllegalStateException`, as the specification requires. The stream supports `mark`/`reset`,
     * which is not decoration: Spring's empty-body check reads one byte and rewinds, and a stream
     * without mark support forces it onto a push-back wrapper instead.
     */
    @Throws(IOException::class)
    override fun getInputStream(): ServletInputStream {
        servletInputStream?.let { return it }
        check(bodyAccess != BodyAccess.READER) {
            "HostServletRequest.getInputStream() was called after getReader(); the servlet " +
                "specification allows only one of the two per request."
        }
        val stream = BufferedBodyStream(bodyBytes)
        servletInputStream = stream
        bodyAccess = BodyAccess.STREAM
        return stream
    }

    /**
     * The buffered body as a character reader, decoded with [getCharacterEncoding].
     *
     * Repeated calls return the same instance; a call after [getInputStream] throws
     * `IllegalStateException`. Throws `UnsupportedEncodingException` when the resolved encoding is
     * one this JVM cannot provide — which can only come from a client-supplied `charset` parameter,
     * since [setCharacterEncoding] validates its argument.
     */
    @Throws(IOException::class)
    override fun getReader(): BufferedReader {
        bodyReader?.let { return it }
        check(bodyAccess != BodyAccess.STREAM) {
            "HostServletRequest.getReader() was called after getInputStream(); the servlet " +
                "specification allows only one of the two per request."
        }
        val charset = requireSupportedCharset(characterEncoding)
        val reader = BufferedReader(InputStreamReader(ByteArrayInputStream(bodyBytes), charset))
        bodyReader = reader
        bodyAccess = BodyAccess.READER
        return reader
    }

    // ===================================================================================
    // Parameters
    //
    // None of the four retained endpoints reads a query parameter
    // (`src/metabase/bookmarks/api.clj:37,48,64,80`), so this exists for specification
    // fidelity and for the unmatched-path rows of the differential suite. It is
    // implemented properly all the same: a half-working parameter map is the kind of gap
    // that surfaces as an obscure Spring failure rather than as a missing feature.
    // ===================================================================================

    /** The first value of the named parameter, or `null` when it is absent. */
    override fun getParameter(name: String?): String? =
        name?.let { parameters[it]?.firstOrNull() }

    /** Every parameter name, in arrival order. */
    override fun getParameterNames(): Enumeration<String> = Collections.enumeration(parameters.keys.toList())

    /**
     * Every value of the named parameter in arrival order, or `null` when it is absent — `null`
     * rather than an empty array, which is what the specification defines and what callers test for.
     */
    override fun getParameterValues(name: String?): Array<String>? =
        name?.let { parameters[it]?.toTypedArray() }

    /** An unmodifiable snapshot of every parameter, as the specification requires. */
    override fun getParameterMap(): MutableMap<String, Array<String>> {
        val snapshot = LinkedHashMap<String, Array<String>>(parameters.size)
        parameters.forEach { (name, values) -> snapshot[name] = values.toTypedArray() }
        return Collections.unmodifiableMap(snapshot)
    }

    // ===================================================================================
    // Attributes — mandatory, not optional
    //
    // Spring stores the parsed request path, the best-matching pattern, the URI template
    // variables and its own error state as request attributes, so `@PathVariable`
    // resolution and the exception-resolver chain both break without a real map here. A
    // plain insertion-ordered map is correct because the instance is thread-confined.
    // ===================================================================================

    /** The named attribute, or `null` when it is absent. */
    override fun getAttribute(name: String?): Any? = name?.let { attributes[it] }

    /** Every attribute name, in the order the attributes were first set. */
    override fun getAttributeNames(): Enumeration<String> = Collections.enumeration(attributes.keys.toList())

    /**
     * Sets, or with a `null` value removes, the named attribute — the specification's own
     * equivalence, which Spring relies on to clear its per-request state.
     *
     * A `null` name throws `IllegalArgumentException`, matching what a real container does: an
     * attribute has no meaning without a name, and silently dropping the call would lose state
     * whose absence surfaces much later and somewhere else.
     */
    override fun setAttribute(name: String?, value: Any?) {
        requireNotNull(name) { "HostServletRequest.setAttribute() requires a non-null attribute name." }
        if (value == null) attributes.remove(name) else attributes[name] = value
    }

    /** Removes the named attribute. A `null` name matches nothing, so there is nothing to remove. */
    override fun removeAttribute(name: String?) {
        name?.let { attributes.remove(it) }
    }

    // ===================================================================================
    // Locale
    // ===================================================================================

    /**
     * The caller's most preferred locale, or [FALLBACK_LOCALE] when the request expressed no usable
     * preference.
     *
     * Never `null`: Spring's locale context holder is established from this on every dispatch. The
     * fallback matches the `-Duser.language=en -Duser.country=US` this tree's builds fix, so the
     * locale used to format anything is the same locally, in CI and under the retained
     * implementation — which the error-body parity of AAP §0.10.2 measures directly.
     */
    override fun getLocale(): Locale = acceptedLocales.first()

    /** Every acceptable locale, most preferred first. Never empty — see [getLocale]. */
    override fun getLocales(): Enumeration<Locale> = Collections.enumeration(acceptedLocales)

    // ===================================================================================
    // Servlet context and the Servlet 6.x additions
    // ===================================================================================

    /**
     * The context this request belongs to, never `null`.
     *
     * Supplied at construction rather than reached for, which is what lets a unit test drive this
     * class with a freshly built [StubServletContext] and no container at all (AAP §0.4.5).
     */
    override fun getServletContext(): ServletContext = servletContext

    /** A stable identifier for this request. See [requestIdentifier]. */
    override fun getRequestId(): String = requestIdentifier

    /**
     * The empty string, which is what the specification prescribes for HTTP/1.1: a protocol-level
     * request identifier exists only for protocols that multiplex requests over one connection.
     */
    override fun getProtocolRequestId(): String = PROTOCOL_REQUEST_ID

    /** The connection this request is attributed to. See [connection] and [InProcessConnection]. */
    override fun getServletConnection(): ServletConnection = connection

    /**
     * An empty map: this request carries no trailer fields, and none can arrive.
     *
     * Trailers reach a container from a chunked transfer encoding. The retained stack has already
     * consumed and re-encoded the entity before the module sees it, so there is no chunked stream
     * left to carry one. Reported as ready ([isTrailerFieldsReady]) because that is accurate — the
     * complete, empty answer is available immediately — rather than leaving a caller waiting for
     * trailers that will never be delivered.
     */
    override fun getTrailerFields(): MutableMap<String, String> = Collections.emptyMap()

    /** `true`: the trailer fields are known, and known to be empty. See [getTrailerFields]. */
    override fun isTrailerFieldsReady(): Boolean = true

    // ===================================================================================
    // Transport metadata
    //
    // None of this is security-relevant here and none of it is read by any bookmarks
    // endpoint. The retained stack owns client-address handling and request logging,
    // entirely outside the module. The values below describe the dispatch honestly: it is
    // an in-process call on the caller's thread, so the peer really is this process and
    // there really is no bound port — the module's no-op web server reports -1 for the
    // same reason (AAP §0.4.4). Inventing a plausible client address would be worse than
    // useless, because a plausible one can be believed.
    // ===================================================================================

    /** `HTTP/1.1`: the protocol the retained stack served this request over. */
    override fun getProtocol(): String = PROTOCOL

    /** `http`. The retained stack terminates TLS outside the module; see [isSecure]. */
    override fun getScheme(): String = SCHEME

    /**
     * `false`, always.
     *
     * Not a claim about the client's connection, which this class cannot see and must not guess at:
     * the dispatch it describes is an in-process call and carries no transport security of its own.
     * Nothing in this module branches on it, and nothing may start to — whether a request arrived
     * over TLS is the retained stack's knowledge, not the module's.
     */
    override fun isSecure(): Boolean = false

    /** The logical server name used to reconstruct [getRequestURL]. */
    override fun getServerName(): String = SERVER_NAME

    /** [UNBOUND_PORT]: nothing binds a port, so there is no server port to report. */
    override fun getServerPort(): Int = UNBOUND_PORT

    /** The loopback host name: the caller is this process. */
    override fun getLocalName(): String = SERVER_NAME

    /** The loopback address: the caller is this process. */
    override fun getLocalAddr(): String = LOOPBACK_ADDRESS

    /** [UNBOUND_PORT]: there is no socket, so no local port. */
    override fun getLocalPort(): Int = UNBOUND_PORT

    /** The loopback address: the peer of an in-process dispatch is this process. */
    override fun getRemoteAddr(): String = LOOPBACK_ADDRESS

    /** The loopback host name: the peer of an in-process dispatch is this process. */
    override fun getRemoteHost(): String = SERVER_NAME

    /** [UNBOUND_PORT]: there is no socket, so no peer port. */
    override fun getRemotePort(): Int = UNBOUND_PORT


    // ===================================================================================
    // The hard prohibition: asynchronous processing
    //
    // AAP §0.7.3 and §0.2.4 forbid any executor, asynchronous servlet, future or thread
    // pool between the Ring handler and the controller. The reason is not tidiness: the
    // permission check resolves the acting principal from thread-local retained state
    // bound per request by the session middleware
    // (`src/metabase/server/middleware/session.clj:385`), so a thread hop does not fail —
    // it silently answers a permission question about the wrong principal, which is the
    // worst failure mode this port has.
    //
    // `IllegalStateException` is chosen deliberately over `UnsupportedOperationException`.
    // It is the type the specification prescribes for "this request cannot be put into
    // asynchronous mode", and Spring probes isAsyncSupported() first and simply declines
    // the asynchronous path; an unexpected exception type would instead surface as an
    // opaque 500.
    // ===================================================================================

    /** `false`. Asynchronous processing is structurally unavailable — see the section note above. */
    override fun isAsyncSupported(): Boolean = false

    /** `false`, always: nothing can have started asynchronous processing, because nothing may. */
    override fun isAsyncStarted(): Boolean = false

    /** Refuses. See the section note above for why, and why with this exception type. */
    override fun startAsync(): AsyncContext = throw asyncRefusal("startAsync()")

    /** Refuses, exactly as [startAsync] does. */
    override fun startAsync(request: ServletRequest, response: ServletResponse): AsyncContext =
        throw asyncRefusal("startAsync(ServletRequest, ServletResponse)")

    /**
     * Refuses. The specification already requires `IllegalStateException` here when the request is
     * not in asynchronous mode, and this request never can be.
     */
    override fun getAsyncContext(): AsyncContext = throw asyncRefusal("getAsyncContext()")

    // ===================================================================================
    // Sessions, cookies and identity — refused, and refused where it is safe to refuse
    // ===================================================================================

    /**
     * `null` when `create` is `false`; refuses when it is `true`.
     *
     * The `false` arity **must** answer `null` without throwing, and that is a verified constraint
     * rather than a courtesy: Spring's flash-map manager calls exactly this on every dispatch, and
     * an exception here would fail every request before the controller was ever reached. `null` is
     * also the specification's own answer for "no current session".
     *
     * The `true` arity refuses, because creating a session would be a lie about where state lives.
     */
    override fun getSession(create: Boolean): HttpSession? {
        if (create) throw unsupported("getSession(true)", SESSION_REASON)
        return null
    }

    /** Refuses: this is the implicitly-creating arity. See [getSession]. */
    override fun getSession(): HttpSession = throw unsupported("getSession()", SESSION_REASON)

    /**
     * Refuses with `IllegalStateException`, which is the type the specification prescribes for
     * "there is no session associated with this request" — and there never is. See [getSession].
     */
    override fun changeSessionId(): String =
        error("HostServletRequest.changeSessionId() has no session to change: $SESSION_REASON")

    /** `null`: no session id is requested, because this module reads none. */
    override fun getRequestedSessionId(): String? = null

    /** `false`: there is no requested session id, so none can be valid. */
    override fun isRequestedSessionIdValid(): Boolean = false

    /** `false`: no session id is read from a cookie here. See [getCookies]. */
    override fun isRequestedSessionIdFromCookie(): Boolean = false

    /** `false`: no session id is read from the URL, and this module's paths carry none. */
    override fun isRequestedSessionIdFromURL(): Boolean = false

    /**
     * `null`, which the specification defines as "this request carries no cookies".
     *
     * Deliberate, on two counts. The module reads no cookie, and the retained stack owns session
     * cookies end to end. And not materializing `Cookie` objects keeps the Metabase session token
     * from being handed around inside the module as a parsed, inviting value.
     *
     * The raw `cookie` header is still readable through [getHeader], because headers are forwarded
     * verbatim for fidelity and filtering one would be a wire-format change. That is exactly why no
     * header value is logged anywhere in this class, and why nothing here holds a logger.
     */
    override fun getCookies(): Array<Cookie>? = null

    /** `null`: this object performs no authentication, so there is no authentication scheme. */
    override fun getAuthType(): String? = null

    /** `null`: identity is the host boundary's answer to give, never this object's. */
    override fun getRemoteUser(): String? = null

    /** `null`, for the same reason as [getRemoteUser]. */
    override fun getUserPrincipal(): Principal? = null

    /**
     * `false`, for every role.
     *
     * Not a permission decision and not a denial that means anything: role membership is not a
     * concept this object has access to. Authorization is asked of the host boundary, whole, and
     * nothing in this module may branch on this member.
     */
    override fun isUserInRole(role: String?): Boolean = false

    /** Refuses: authentication belongs to the host boundary (AAP §0.9.2). */
    @Throws(IOException::class, ServletException::class)
    override fun authenticate(response: HttpServletResponse): Boolean =
        throw unsupported("authenticate(HttpServletResponse)", IDENTITY_REASON)

    /** Refuses, for the same reason as [authenticate]. No argument value appears in the message. */
    @Throws(ServletException::class)
    override fun login(username: String?, password: String?): Unit =
        throw unsupported("login(String, String)", IDENTITY_REASON)

    /** Refuses, for the same reason as [authenticate]. */
    @Throws(ServletException::class)
    override fun logout(): Unit = throw unsupported("logout()", IDENTITY_REASON)

    // ===================================================================================
    // Multipart, protocol upgrade and dispatch — refused
    // ===================================================================================

    /**
     * Refuses. No endpoint under this prefix accepts a multipart body: an endpoint opts into
     * multipart handling explicitly in the retained implementation
     * (`src/metabase/api/macros.clj:646-670`) and none of the four does.
     *
     * Unreachable in practice, which was checked rather than hoped for: Spring's multipart
     * resolution tests [getContentType] for a `multipart/` prefix before touching this member, and
     * this module's endpoints accept JSON.
     */
    @Throws(IOException::class, ServletException::class)
    override fun getParts(): MutableCollection<Part> = throw unsupported("getParts()", MULTIPART_REASON)

    /** Refuses, for the same reason as [getParts]. */
    @Throws(IOException::class, ServletException::class)
    override fun getPart(name: String?): Part? = throw unsupported("getPart(String)", MULTIPART_REASON)

    /**
     * Refuses. A protocol upgrade hands the connection to a handler that outlives the request, and
     * there is no connection here to hand over — see [getServletConnection].
     */
    @Throws(IOException::class, ServletException::class)
    override fun <T : HttpUpgradeHandler> upgrade(handlerClass: Class<T>): T = throw unsupported(
        "upgrade(Class)",
        "this module dispatches one synchronous call and owns no connection to hand over.",
    )

    /**
     * `null`: there is no dispatch infrastructure inside the module.
     *
     * `null` rather than a throw, deliberately. The specification defines `null` as "this servlet
     * container cannot return a dispatcher", collaborators test for it, and a throw here would turn
     * an optional capability probe into a 500.
     */
    override fun getRequestDispatcher(path: String?): RequestDispatcher? = null

    // ===================================================================================
    // Private helpers
    // ===================================================================================

    /** The recorded header for `name`, matched case-insensitively; `null` for absent or `null`. */
    private fun fieldFor(name: String?): HeaderField? =
        name?.let { headerFields[it.lowercase(Locale.ROOT)] }

    /**
     * Parses the parameters: the query string first, then a form-encoded body, which is the order
     * the specification prescribes.
     *
     * The body contributes **only** when the content type is form-encoded. That restriction is
     * load-bearing rather than cautious: parsing a JSON body as parameters would produce nonsense
     * entries, and doing it by consuming the stream would leave `@RequestBody` deserialization with
     * an empty body. Reading the buffer here is safe precisely because it is a buffer — a
     * subsequent [getInputStream] still yields the complete body.
     *
     * Decoding matches the retained stack's form decoding exactly, which is what makes any
     * parameter this module ever sees identical to the one the retained implementation would have
     * seen: tokens are split on `&` with empty tokens skipped, a token is split at its **first**
     * `=`, a token with no `=` yields an empty value, a token beginning with `=` yields an empty
     * name, and a token whose name or value cannot be percent-decoded is dropped rather than
     * failing the request.
     *
     * One divergence is known and deliberate. The retained middleware's decoder inspects the
     * *whole* query string for an `=` and returns no parameters at all when there is none, so a
     * query string of `flag` alone yields nothing there and `flag=""` here. The specification is
     * unambiguous on this point and is followed; the divergence is unobservable because no endpoint
     * under this prefix reads a query parameter.
     */
    private fun parseParameters(): Map<String, List<String>> {
        val collected = LinkedHashMap<String, MutableList<String>>()
        hostRequest.queryString?.let { appendFormEncoded(it, QUERY_STRING_CHARSET, collected) }
        if (isFormUrlEncoded()) {
            val charset = charsetOrDefault(characterEncoding)
            appendFormEncoded(String(bodyBytes, charset), charset, collected)
        }
        return collected.mapValues { (_, values) -> values.toList() }
    }

    /** `true` when the body is a form-encoded entity, ignoring any parameters on the media type. */
    private fun isFormUrlEncoded(): Boolean =
        mediaTypeOf(contentTypeHeader)?.equals(FORM_MEDIA_TYPE, ignoreCase = true) == true

    /**
     * The locales named by `accept-language`, most preferred first, or [FALLBACK_LOCALE] when the
     * header is absent or names nothing usable.
     *
     * Every value of the header is considered, joined as the list it semantically is. A range with
     * `q=0` is dropped, because zero quality means "not acceptable"; a wildcard and any tag with no
     * language are dropped as unusable. Equal qualities keep arrival order, since the sort is
     * stable.
     */
    private fun parseAcceptedLocales(): List<Locale> {
        val header = fieldFor(ACCEPT_LANGUAGE_KEY)?.values?.joinToString(LIST_SEPARATOR.toString())
            ?: return listOf(FALLBACK_LOCALE)
        val ranked = header.split(LIST_SEPARATOR)
            .mapNotNull(::parseLanguageRange)
            .sortedByDescending { it.second }
            .map { it.first }
        return ranked.ifEmpty { listOf(FALLBACK_LOCALE) }
    }

    /** One `accept-language` entry as a locale and its quality, or `null` when it is unusable. */
    private fun parseLanguageRange(entry: String): Pair<Locale, Double>? {
        val parts = entry.split(MEDIA_TYPE_PARAMETER_SEPARATOR)
        val tag = parts.first().trim()
        if (tag.isEmpty() || tag == WILDCARD_LANGUAGE_RANGE) return null
        val quality = parts.drop(1)
            .map { it.trim() }
            .firstOrNull { it.startsWith(QUALITY_PARAMETER_PREFIX, ignoreCase = true) }
            ?.substringAfter(NAME_VALUE_SEPARATOR)
            ?.trim()
            ?.toDoubleOrNull()
            ?: DEFAULT_QUALITY
        val locale = Locale.forLanguageTag(tag)
        // A zero quality means "not acceptable", and a tag with no language is unusable.
        return if (quality <= 0.0 || locale.language.isEmpty()) null else locale to quality
    }

    /**
     * The buffered body as a [ServletInputStream].
     *
     * `isReady()` is unconditionally `true` and `isFinished()` is exact, because the whole entity is
     * already in memory — there is nothing to wait for. `mark`/`reset` are supported for the reason
     * given on [getInputStream]. `setReadListener` refuses with `IllegalStateException`, which is
     * what the specification prescribes when the request is not in asynchronous mode: a non-blocking
     * read requires asynchronous processing, and this module has none.
     */
    private class BufferedBodyStream(bytes: ByteArray) : ServletInputStream() {

        private val delegate = ByteArrayInputStream(bytes)

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun available(): Int = delegate.available()

        override fun skip(n: Long): Long = delegate.skip(n)

        override fun markSupported(): Boolean = true

        override fun mark(readlimit: Int) = delegate.mark(readlimit)

        override fun reset() = delegate.reset()

        override fun close() = delegate.close()

        override fun isFinished(): Boolean = delegate.available() == 0

        override fun isReady(): Boolean = true

        override fun setReadListener(readListener: ReadListener?): Unit = error(
            "HostServletRequest.getInputStream().setReadListener() is not supported: a non-blocking " +
                "read requires asynchronous processing, which this module does not support because " +
                "dispatch must stay on the caller's thread."
        )
    }

    /**
     * The connection a request dispatched in-process is attributed to.
     *
     * There is no socket and no bound port: the module is entered by a direct call on the caller's
     * thread. Reporting `http/1.1` — the identifier the specification defines for HTTP/1.1 — with an
     * empty protocol connection id is the honest description of that, since only a multiplexing
     * protocol has a distinct connection identity, and it is what [isSecure] on this connection is
     * `false` for as well.
     */
    private class InProcessConnection(private val identifier: String) : ServletConnection {

        override fun getConnectionId(): String = identifier

        override fun getProtocol(): String = CONNECTION_PROTOCOL

        override fun getProtocolConnectionId(): String = PROTOCOL_CONNECTION_ID

        override fun isSecure(): Boolean = false
    }

    private companion object {

        // ---- The path model -----------------------------------------------------------

        /** A path-wildcard mapping contributes no servlet path. See [getServletPath]. */
        private const val SERVLET_PATH: String = ""

        /** The scheme, and the separator [getRequestURL] joins it to the authority with. */
        private const val SCHEME: String = "http"
        private const val SCHEME_SEPARATOR: String = "://"
        private const val PORT_SEPARATOR: Char = ':'

        /** Omitted from [getRequestURL], per the URI syntax, when it is the port in use. */
        private const val DEFAULT_HTTP_PORT: Int = 80

        // ---- Transport constants ------------------------------------------------------

        private const val PROTOCOL: String = "HTTP/1.1"
        private const val CONNECTION_PROTOCOL: String = "http/1.1"
        private const val PROTOCOL_REQUEST_ID: String = ""
        private const val PROTOCOL_CONNECTION_ID: String = ""
        private const val REQUEST_ID_PREFIX: String = "mb-bookmarks-"
        private const val SERVER_NAME: String = "localhost"
        private const val LOOPBACK_ADDRESS: String = "127.0.0.1"

        /** No port is bound, which is also what this module's no-op web server reports. */
        private const val UNBOUND_PORT: Int = -1

        // ---- Header names, all lower-cased because that is the lookup key --------------

        private const val CONTENT_TYPE_KEY: String = "content-type"
        private const val CONTENT_LENGTH_KEY: String = "content-length"
        private const val ACCEPT_LANGUAGE_KEY: String = "accept-language"

        /** The specification's "no such header" answer for the two typed header accessors. */
        private const val HEADER_ABSENT: Int = -1

        // ---- Media type and parameter syntax ------------------------------------------

        private const val FORM_MEDIA_TYPE: String = "application/x-www-form-urlencoded"
        private const val CHARSET_PARAMETER_PREFIX: String = "charset="
        private const val QUALITY_PARAMETER_PREFIX: String = "q="
        private const val WILDCARD_LANGUAGE_RANGE: String = "*"
        private const val DEFAULT_QUALITY: Double = 1.0
        private const val MEDIA_TYPE_PARAMETER_SEPARATOR: Char = ';'
        private const val LIST_SEPARATOR: Char = ','
        private const val PARAMETER_SEPARATOR: Char = '&'
        private const val NAME_VALUE_SEPARATOR: Char = '='
        private const val QUOTE: Char = '"'

        /** Two-digit years in the obsolete date format resolve into 1970-2069, as HTTP intends. */
        private const val TWO_DIGIT_YEAR_BASE: Int = 1970

        // ---- Reasons shared by more than one refusal ----------------------------------

        private const val SESSION_REASON: String =
            "this module is stateless and the retained host stack owns sessions end to end."

        private const val IDENTITY_REASON: String =
            "identity and authorization are the host boundary's business, and the module reaches " +
                "them only through the facade."

        private const val MULTIPART_REASON: String =
            "no endpoint under this prefix accepts a multipart body, so no multipart parsing exists " +
                "here to expose."

        // ---- Values that cannot be `const` --------------------------------------------

        /**
         * The character encoding assumed when the content type names none — exact parity with the
         * retained middleware's `(or (req/character-encoding req) "UTF-8")`
         * (`src/metabase/server/middleware/json.clj:97`).
         */
        private val DEFAULT_CHARACTER_ENCODING: String = StandardCharsets.UTF_8.name()

        /**
         * The charset a query string is percent-decoded with. Fixed at UTF-8 rather than taken from
         * the content type, which describes the *body*: the retained stack's query decoding is
         * UTF-8 too, so this is parity rather than preference.
         */
        private val QUERY_STRING_CHARSET: Charset = StandardCharsets.UTF_8

        /** Used when the request expresses no usable locale preference. See [getLocale]. */
        private val FALLBACK_LOCALE: Locale = Locale.US

        /** Collapses the run of spaces the `asctime` date format pads a single-digit day with. */
        private val WHITESPACE_RUN: Regex = Regex("\\s+")

        /**
         * The three date formats a container is obliged to accept, in the order they are tried:
         * RFC 1123, the obsolete RFC 850/1036 form, and the ANSI C `asctime` form. The last two are
         * built rather than taken from a constant because neither has a JDK counterpart — the
         * obsolete form needs a reduced two-digit year and the `asctime` form carries no zone at
         * all, so UTC is supplied for it. All three are immutable and thread-safe, which is why
         * holding them statically does not contradict this class's no-static-mutable-state rule.
         */
        private val HTTP_DATE_FORMATS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.RFC_1123_DATE_TIME,
            DateTimeFormatterBuilder()
                .parseCaseInsensitive()
                .appendPattern("EEEE, dd-MMM-")
                .appendValueReduced(ChronoField.YEAR, 2, 2, TWO_DIGIT_YEAR_BASE)
                .appendPattern(" HH:mm:ss ")
                .appendOffset("+HHMM", "GMT")
                .toFormatter(Locale.US),
            DateTimeFormatterBuilder()
                .parseCaseInsensitive()
                .appendPattern("EEE MMM d HH:mm:ss yyyy")
                .toFormatter(Locale.US)
                .withZone(ZoneOffset.UTC),
        )

        // ---- Pure helpers -------------------------------------------------------------

        /**
         * Builds the case-insensitive header view, keyed by lower-cased name, in arrival order.
         *
         * `content-length` is the one header whose value is replaced, with `bufferedLength`, and
         * doing it **here** rather than only in [getContentLength] is what makes the override
         * effective. Spring builds its own header collection by enumerating [getHeaderNames] and
         * [getHeaders] and consults [getContentLength] only when that collection carries no length
         * of its own — so a stale inbound `content-length` left in the enumeration would win, and
         * would make the message converter truncate the body or block for bytes that cannot arrive.
         *
         * A header the request did not send is **not** synthesized: headers are forwarded verbatim,
         * and a length nobody sent is not this class's to invent. Nothing is lost by that, because
         * the [getContentLength] fallback answers with the same buffered length.
         *
         * Two names differing only in case are merged, values in encounter order, under the first
         * spelling seen. The seam delivers lower-cased names so this cannot arise today; handling it
         * costs nothing and avoids one silently dropped header if that ever changes.
         */
        private fun buildHeaderView(
            headers: Map<String, List<String>>,
            bufferedLength: Int,
        ): Map<String, HeaderField> {
            val view = LinkedHashMap<String, HeaderField>(headers.size)
            headers.forEach { (name, values) ->
                val key = name.lowercase(Locale.ROOT)
                val existing = view[key]
                view[key] = HeaderField(
                    name = existing?.name ?: name,
                    values = if (existing == null) values.toList() else existing.values + values,
                )
            }
            view[CONTENT_LENGTH_KEY]?.let { declared ->
                view[CONTENT_LENGTH_KEY] = HeaderField(declared.name, listOf(bufferedLength.toString()))
            }
            return view
        }

        /** The media type of a content type header, without its parameters; `null` for `null`. */
        private fun mediaTypeOf(contentType: String?): String? =
            contentType?.substringBefore(MEDIA_TYPE_PARAMETER_SEPARATOR)?.trim()

        /**
         * The `charset` parameter of a content type header, or `null` when it carries none.
         * Surrounding quotes are stripped, as the media type grammar allows them.
         */
        private fun charsetParameterOf(contentType: String?): String? =
            contentType
                ?.split(MEDIA_TYPE_PARAMETER_SEPARATOR)
                ?.drop(1)
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith(CHARSET_PARAMETER_PREFIX, ignoreCase = true) }
                ?.substringAfter(NAME_VALUE_SEPARATOR)
                ?.trim()
                ?.trim(QUOTE)
                ?.takeIf { it.isNotEmpty() }

        /**
         * Appends every name/value pair of a form-encoded string. See [parseParameters] for the
         * decoding rules and the one documented divergence.
         */
        private fun appendFormEncoded(
            encoded: String,
            charset: Charset,
            into: MutableMap<String, MutableList<String>>,
        ) {
            encoded.split(PARAMETER_SEPARATOR).forEach { token ->
                if (token.isEmpty()) return@forEach
                val separator = token.indexOf(NAME_VALUE_SEPARATOR)
                val rawName = if (separator < 0) token else token.substring(0, separator)
                val rawValue = if (separator < 0) "" else token.substring(separator + 1)
                val name = percentDecode(rawName, charset) ?: return@forEach
                val value = percentDecode(rawValue, charset) ?: return@forEach
                into.getOrPut(name) { mutableListOf() }.add(value)
            }
        }

        /**
         * Percent-decodes one form-encoded token, or `null` when it cannot be decoded.
         *
         * `null` rather than a throw, and rather than the raw text: the retained stack's decoder
         * drops a pair it cannot decode, so a malformed query string yields fewer parameters on
         * both implementations instead of a 400 on one of them.
         */
        private fun percentDecode(raw: String, charset: Charset): String? =
            try {
                URLDecoder.decode(raw, charset)
            } catch (_: IllegalArgumentException) {
                null
            }

        /**
         * The named charset, or `UnsupportedEncodingException` when this JVM cannot provide it —
         * the specification's contract for both [setCharacterEncoding] and [getReader].
         */
        private fun requireSupportedCharset(name: String): Charset {
            val charset = try {
                Charset.forName(name)
            } catch (_: IllegalCharsetNameException) {
                null
            } catch (_: UnsupportedCharsetException) {
                null
            }
            return charset ?: throw UnsupportedEncodingException(
                "HostServletRequest cannot use the character encoding '$name': it is not available " +
                    "in this JVM."
            )
        }

        /**
         * The named charset, falling back to UTF-8 when it is unusable.
         *
         * Used only by parameter parsing, which the specification gives no way to report a failure
         * from: [getParameter] and its siblings throw nothing, so a client-supplied nonsense
         * `charset` must not turn a parameter lookup into an error. [getReader], which *can* report
         * it, uses [requireSupportedCharset] instead and does report it.
         */
        private fun charsetOrDefault(name: String): Charset =
            try {
                requireSupportedCharset(name)
            } catch (_: UnsupportedEncodingException) {
                QUERY_STRING_CHARSET
            }

        /**
         * Parses an HTTP date into milliseconds since the epoch, trying each of [HTTP_DATE_FORMATS]
         * in turn and throwing `IllegalArgumentException` when none matches, as the specification
         * requires.
         *
         * The header **name** appears in the failure message and the header **value** deliberately
         * does not: an exception message can reach a log, and no value passing through this object
         * is written to one.
         */
        private fun parseHttpDate(name: String?, value: String): Long {
            val normalised = WHITESPACE_RUN.replace(value.trim(), " ")
            HTTP_DATE_FORMATS.forEach { format ->
                try {
                    return Instant.from(format.parse(normalised)).toEpochMilli()
                } catch (_: DateTimeException) {
                    // Not this format; try the next of the three the specification requires.
                }
            }
            throw IllegalArgumentException(
                "HostServletRequest.getDateHeader() cannot parse the '$name' header as a date: the " +
                    "value matches none of RFC 1123, RFC 850 or asctime. Its content is omitted " +
                    "from this message deliberately."
            )
        }

        /** The refusal every asynchronous member throws. See the section note on [startAsync]. */
        private fun asyncRefusal(member: String): IllegalStateException = IllegalStateException(
            "HostServletRequest.$member is not supported: this module is dispatched synchronously " +
                "on the caller's thread, because the acting principal lives in thread-local state " +
                "bound per request by the retained session middleware and a thread hop would lose " +
                "it silently. isAsyncSupported() reports false for the same reason."
        )

        /** The refusal every deliberately unsupported member throws, naming itself and its reason. */
        private fun unsupported(member: String, reason: String): UnsupportedOperationException =
            UnsupportedOperationException("HostServletRequest.$member is not supported: $reason")
    }

}
