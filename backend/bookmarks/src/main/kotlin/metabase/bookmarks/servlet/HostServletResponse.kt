/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf; enterprise-standard best
 * practice applies in their place. The binding constraints are the plan's own: the one-seam rule
 * (no host-language type is named here, and the only type from the compat SPI this file names is
 * `HostResponse` — both enforced on compiled bytecode and on source string literals), a frozen wire
 * format (status codes, header names, body bytes, and the presence or absence of each, are
 * preserved exactly), and synchronous dispatch only — no executor, thread, future or timer appears
 * anywhere below, because the acting principal lives in thread-local host state bound per request
 * by the session middleware (`src/metabase/server/middleware/session.clj:385`).
 */
package metabase.bookmarks.servlet

import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletResponse
import metabase.compat.HostResponse
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.Charset
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.StandardCharsets
import java.nio.charset.UnsupportedCharsetException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.function.Supplier

/**
 * The recording [HttpServletResponse] the ported `bookmarks` module hands to Spring's
 * `DispatcherServlet`, and the single place the wire format of every `/api/bookmark` response is
 * decided.
 *
 * ## Why this class exists, in one paragraph
 *
 * The module answers the host with a byte array. The retained response middleware will not touch
 * those bytes — `wrap-streamed-json-response*` serializes a body only when it is a Clojure
 * collection (`src/metabase/server/middleware/json.clj:62-68`), and a byte array is not one — while
 * the fallback that follows it assigns `text/plain` only when the body is a `String` and
 * `application/json; charset=utf-8` for everything else
 * (`src/metabase/server/middleware/misc.clj:36-41`). A byte array is never a `String`, so leaving
 * the content type unstated would label **every** response, including the plain-text error bodies,
 * as JSON. This class therefore states it: JSON for a JSON body, plain text for the status-code-only
 * errors, and nothing at all for a null-bodied `204`.
 *
 * ## The three literals that matter
 *
 * [JSON_CONTENT_TYPE], [TEXT_PLAIN_CONTENT_TYPE] and [CONTENT_TYPE_HEADER] are copied from the
 * retained middleware (`src/metabase/server/middleware/misc.clj:39-41` and
 * `src/metabase/server/middleware/json.clj:67`) rather than paraphrased. The charset parameter's
 * spelling and position, the absence of a charset on `text/plain`, and the exact casing of the
 * header name are all observable: the fallback destructures the header map on the literal name
 * `Content-Type`, so a differently-cased key is invisible to it and it appends a second, wrong
 * content type. Whatever converts a [HostResponse] into a host response map must preserve that
 * spelling for the same reason.
 *
 * ## What is emitted, and what is dropped
 *
 * | Situation | `Content-Type` | Body |
 * |---|---|---|
 * | nothing was written (both `204`s) | omitted entirely | `null` |
 * | a JSON media type | exactly `application/json; charset=utf-8` | the bytes |
 * | `text/plain`, with or without a charset | exactly `text/plain` | the bytes |
 * | anything else | verbatim | the bytes |
 *
 * `Content-Length` and `Transfer-Encoding` are recorded and then dropped: the retained
 * implementation sets neither, the container derives them from the byte body, and `wrap-gzip` sits
 * outside the content-type middleware (`src/metabase/server/handler.clj:108-110`) so a stale length
 * would corrupt a compressed response. Nothing else is removed, nothing is renamed, and no header
 * is ever synthesized — in particular no cache, security or version header, because the retained
 * stack owns all three (`src/metabase/server/middleware/security.clj:588` merges a module-set
 * header *over* its own, and `src/metabase/server/middleware/misc.clj:18-23` owns the version
 * header) and the parity comparison is made over an allow-list that includes `Cache-Control` and
 * every `X-` prefixed header.
 *
 * ## Status and headers are carried, never corrected
 *
 * Whatever status Spring sets is the status emitted; nothing here rewrites a status or synthesizes a
 * header to make one look more like the retained answer.
 *
 * There is one status this class will never see, and it is worth recording where the reasoning
 * lives, because "why is there no `405` handling?" is otherwise a question every reader has to
 * re-derive. An unmatched path or an unmatched method under the prefix never reaches Spring at all:
 * `metabase.bookmarks.BookmarksModule.handle` matches the request against its four published
 * operations first and **declines** anything else by returning no response, so no
 * `DispatcherServlet`, no handler mapping and no instance of this class is involved. The declined
 * request falls through the host's own routing to `not-found-handler`
 * (`src/metabase/api_routes/routes.clj:150-156`), which is exactly where the retained namespace
 * handler's `(respond nil)` (`src/metabase/api/macros.clj:773-775`) falls through to as well. The
 * retained answer is therefore reused rather than reproduced.
 *
 * Two facts about that answer, verified rather than assumed, because a future reader may be tempted
 * to "improve" the module's decline into a locally generated response:
 *
 *  - **There is no `405` anywhere.** Both an unmatched path and an unmatched method end at the same
 *    `404`; the plan's phrase "the router's own 404 or 405" is imprecise.
 *  - **The body is JSON, not plain text.** `not-found-handler`'s body is
 *    `(deferred-tru "API endpoint does not exist.")` (`src/metabase/api_routes/routes.clj:153`),
 *    which is a `UserLocalizedString` record (`src/metabase/util/i18n.clj:122`). A record is
 *    `coll?`, so `wrap-streamed-json-response` encodes it and sets the content type
 *    (`src/metabase/server/middleware/json.clj:63-67`), and its registered encoder writes it as a
 *    JSON string (`src/metabase/util/i18n.clj:132-139`). The wire result is `404` with the
 *    JSON-quoted string `"API endpoint does not exist."` under
 *    `application/json; charset=utf-8` — localized by the host, in the caller's locale.
 *
 * ## Lifecycle and threading
 *
 * One instance per request, confined to the thread that created it. The module builds one alongside
 * its request adapter and dispatches synchronously; there is no synchronization here, no cache, no
 * shared instance and no static mutable state — the only static member is an immutable, thread-safe
 * date formatter. The buffer is unbounded and in memory, so the response is never auto-committed by
 * buffer overflow: it commits only on an explicit [flushBuffer] or [sendError], which is what lets
 * an exception handler replace an already-written body, exactly as a container with a large enough
 * buffer would. The body is flushed exactly once, by [toHostResponse].
 *
 * Once committed, every mutator is a no-op or refuses, uniformly and in the way the specification
 * describes for each: [setStatus], [setHeader], [addHeader], [setContentType] and
 * [setCharacterEncoding] ignore the call silently, while [reset], [resetBuffer] and [setBufferSize]
 * throw, because those three are specified to. `sendError` is the one deliberate exception and is the
 * only path that writes through the guard; its own documentation says why, and it is asserted rather
 * than merely asserted about (`BookmarkServiceTest`, the servlet-adapter region). A late mutation that
 * silently succeeded would be worse than either behaviour: the module would emit a status or a header
 * that no real container would have let it emit, so a difference between this adapter and production
 * Jetty would surface only outside the tests.
 *
 * Nothing here logs. A body or a header value can carry a bookmark name or a session cookie, and no
 * diagnostic is worth writing either to a log.
 *
 * @see toHostResponse the conversion every response passes through
 */
// One rule is suppressed, by name and for one reason: `HttpServletResponse` plus `ServletResponse`
// declare forty-odd members and every one of them is implemented here, so a member-count threshold
// measures the servlet API rather than this class. Nothing else is suppressed — the seam checks,
// the compiler warnings and every other analysis rule run against this file unmodified.
@Suppress("TooManyFunctions")
class HostServletResponse : HttpServletResponse {

    /** One recorded header: the name as the caller spelled it, and every value in write order. */
    private class HeaderField(val name: String, val values: MutableList<String> = mutableListOf())

    /**
     * Headers keyed by lower-cased name, in insertion order.
     *
     * The key makes every lookup ([containsHeader], [getHeader], [getHeaders]) case-insensitive, as
     * HTTP requires, while [HeaderField.name] keeps the caller's own casing for emission so a
     * header Spring set is reproduced as Spring wrote it. The content type is the single exception:
     * it is always stored under [CONTENT_TYPE_HEADER], for the reason in the class documentation.
     */
    private val headers = LinkedHashMap<String, HeaderField>()

    /** The status code, defaulting to `200` as the servlet specification requires. */
    private var statusCode: Int = HttpServletResponse.SC_OK

    /** The single body buffer, shared by the output stream and the writer. */
    private val buffer = ByteArrayOutputStream(DEFAULT_BUFFER_SIZE)

    /**
     * `true` once a byte or a character has actually reached [buffer].
     *
     * Obtaining a stream or a writer does not set it — Spring routinely obtains one and writes
     * nothing — and neither does a zero-length write. This flag, not the status code, is what
     * decides `null` versus an empty body in [toHostResponse].
     */
    private var wroteAnything = false

    /**
     * The one sink both the output stream and the writer write through, so "was anything written"
     * has a single answer regardless of which the caller chose.
     */
    private val sink: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            buffer.write(b)
            wroteAnything = true
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) {
                buffer.write(b, off, len)
                wroteAnything = true
            }
        }

        override fun flush() = buffer.flush()
    }

    /** The lazily created output stream; non-null once [getOutputStream] has been called. */
    private var servletOutputStream: ServletOutputStream? = null

    /** The lazily created writer; non-null once [getWriter] has been called. */
    private var printWriter: PrintWriter? = null

    /**
     * The response character encoding, defaulting to `UTF-8`.
     *
     * This deliberately departs from the specification's historical `ISO-8859-1` default, and the
     * departure is legitimate on three counts. Servlet 6.1 makes the context-configured response
     * encoding the container default, and the stub context this module supplies reports `UTF-8`.
     * The content type the retained stack emits is `application/json; charset=utf-8`
     * (`src/metabase/server/middleware/json.clj:67`), so any other default would contradict the
     * label on the wire. And the test and build JVMs both fix `-Dfile.encoding=UTF-8`
     * (`backend/gradle.properties:58`), so `UTF-8` is what every other byte-boundary in the module
     * already uses. Every conversion below names its charset explicitly rather than relying on a
     * platform default.
     */
    private var characterEncoding: String = DEFAULT_CHARACTER_ENCODING

    /**
     * `true` once a caller has named a charset explicitly, through [setCharacterEncoding] or a
     * `charset` parameter on [setContentType].
     *
     * [getContentType] uses it to decide whether to report a charset the caller never asked for,
     * which is the behaviour the specification describes.
     */
    private var charsetSetExplicitly = false

    /** `true` once [flushBuffer] or [sendError] has committed the response. */
    private var committed = false

    /** The advisory buffer size; see [getBufferSize]. */
    private var bufferSize: Int = DEFAULT_BUFFER_SIZE

    /** The locale recorded by [setLocale]; see there for why it emits no header. */
    private var locale: Locale? = null

    /** The trailer-field supplier recorded by [setTrailerFields]; never written to the wire. */
    private var trailerFields: Supplier<MutableMap<String, String>>? = null

    /**
     * The content length a caller declared, recorded and then dropped.
     *
     * Kept rather than discarded so that a declared length is visible to a reader and to a test
     * instead of vanishing without trace, and exposed read-only for the same reason. It is
     * deliberately never emitted as a header — see the class documentation.
     */
    var declaredContentLength: Long? = null
        private set

    // ---------------------------------------------------------------------------------------
    // Status
    // ---------------------------------------------------------------------------------------

    /**
     * Records the status code verbatim. No value is validated, rewritten or rejected.
     *
     * Ignored once the response is committed, silently, which is what a real container does: the
     * status line has notionally already gone out, so there is nothing left to change and the
     * specification gives `setStatus` no exception to throw. [sendError] deliberately does **not**
     * go through here -- see there.
     */
    override fun setStatus(sc: Int) {
        if (committed) {
            return
        }
        statusCode = sc
    }

    /** The status code recorded so far, `200` if nothing set one. */
    override fun getStatus(): Int = statusCode

    // ---------------------------------------------------------------------------------------
    // Headers
    // ---------------------------------------------------------------------------------------

    /**
     * Sets [name] to [value], replacing every existing value for it.
     *
     * A `null` [value] removes the header, as the specification requires. A `name` naming the
     * content type is routed to [setContentType] so that the two spellings of the same operation
     * cannot disagree — Spring writes the content type through both paths depending on the message
     * converter, and a container coalesces them the same way.
     *
     * Ignored once the response is committed, both when setting a value and when removing one — a
     * removal is a mutation of the header map like any other, and a container that had already sent
     * the headers could no longer take one back.
     */
    override fun setHeader(name: String?, value: String?) {
        if (committed) {
            return
        }
        val headerName = name ?: return
        when {
            isContentTypeHeader(headerName) -> setContentType(value)
            value == null -> headers.remove(headerKey(headerName))
            else -> recordHeader(headerName, value, append = false)
        }
    }

    /**
     * Adds [value] to [name], keeping any value already recorded for it.
     *
     * A `null` [value] adds nothing. The content type is single-valued on the wire, so adding it is
     * treated as setting it, for the reason given in [setHeader]. Ignored once the response is
     * committed, for the same reason.
     */
    override fun addHeader(name: String?, value: String?) {
        if (committed) {
            return
        }
        val headerName = name ?: return
        when {
            isContentTypeHeader(headerName) -> setContentType(value)
            value != null -> recordHeader(headerName, value, append = true)
            else -> Unit // A null value adds nothing, as the specification requires.
        }
    }

    /** Sets [name] to the decimal rendering of [value]. */
    override fun setIntHeader(name: String?, value: Int) = setHeader(name, value.toString())

    /** Adds the decimal rendering of [value] to [name]. */
    override fun addIntHeader(name: String?, value: Int) = addHeader(name, value.toString())

    /**
     * Sets [name] to [date] — epoch milliseconds — formatted as an RFC 1123 HTTP date in GMT.
     *
     * The format is fixed at two digits for the day of month and the literal zone `GMT`, which is
     * what HTTP requires and what a container emits. It is built with an explicit `Locale.US`, so no
     * host locale can change the month or weekday text.
     */
    override fun setDateHeader(name: String?, date: Long) = setHeader(name, formatHttpDate(date))

    /** Adds [date] to [name], formatted as in [setDateHeader]. */
    override fun addDateHeader(name: String?, date: Long) = addHeader(name, formatHttpDate(date))

    /** `true` when a header of this name has been recorded, matched case-insensitively. */
    override fun containsHeader(name: String?): Boolean =
        name != null && headers.containsKey(headerKey(name))

    /** The first value recorded for [name], or `null` when the header is absent. */
    override fun getHeader(name: String?): String? {
        val field = name?.let { headers[headerKey(it)] } ?: return null
        return field.values.firstOrNull()
    }

    /**
     * Every value recorded for [name], in write order; empty when the header is absent.
     *
     * The returned collection is a copy: mutating it cannot alter the recorded response.
     */
    override fun getHeaders(name: String?): MutableCollection<String> {
        val field = name?.let { headers[headerKey(it)] } ?: return ArrayList()
        return ArrayList(field.values)
    }

    /**
     * The recorded header names, in insertion order and with the casing they were written in.
     *
     * The returned collection is a copy, for the reason given in [getHeaders].
     */
    override fun getHeaderNames(): MutableCollection<String> =
        headers.values.mapTo(ArrayList(headers.size)) { it.name }

    // ---------------------------------------------------------------------------------------
    // Content type and character encoding
    // ---------------------------------------------------------------------------------------

    /**
     * Records the content type, and adopts any `charset` parameter it carries.
     *
     * A `null` [type] removes the content type. Per the specification the call has no effect once
     * the response is committed, and the charset half has no effect once a writer has been obtained
     * — a writer has already fixed the encoding its characters are converted with, so honouring a
     * later charset would mislabel bytes that are already encoded.
     *
     * The value is stored under [CONTENT_TYPE_HEADER] exactly, and normalized on the way out by
     * [toHostResponse]; nothing is normalized here, so [getContentType] reports back what the caller
     * actually said.
     */
    override fun setContentType(type: String?) {
        if (committed) {
            return
        }
        if (type == null) {
            headers.remove(CONTENT_TYPE_KEY)
            return
        }
        if (printWriter == null) {
            charsetParameterOf(type)?.let { charsetName ->
                characterEncoding = charsetName
                charsetSetExplicitly = true
            }
        }
        recordHeader(CONTENT_TYPE_HEADER, type, append = false)
    }

    /**
     * The effective content type, including the charset when one applies, or `null` when none was
     * set.
     *
     * A charset is appended only when the caller named one explicitly and did not already spell it
     * into the content type itself, which keeps the reported value equal to what the caller asked
     * for rather than to this class's `UTF-8` default.
     */
    override fun getContentType(): String? {
        val declared = headers[CONTENT_TYPE_KEY]?.values?.lastOrNull() ?: return null
        return when {
            charsetParameterOf(declared) != null -> declared
            charsetSetExplicitly -> "$declared;charset=$characterEncoding"
            else -> declared
        }
    }

    /**
     * Sets the character encoding by name; `null` restores the `UTF-8` default.
     *
     * Ignored once the response is committed or a writer has been obtained, as the specification
     * requires and for the reason given in [setContentType].
     */
    override fun setCharacterEncoding(encoding: String?) = applyCharacterEncoding(encoding)

    /**
     * Sets the character encoding from a [Charset] — the Servlet 6.1 arity — delegating to
     * [setCharacterEncoding] so both spellings behave identically.
     */
    override fun setCharacterEncoding(charset: Charset?) = applyCharacterEncoding(charset?.name())

    /** The character encoding in effect; never `null`, and `UTF-8` unless a caller changed it. */
    override fun getCharacterEncoding(): String = characterEncoding

    /**
     * Records a declared content length without emitting it.
     *
     * See [declaredContentLength] and the class documentation for why the header is dropped.
     */
    override fun setContentLength(len: Int) {
        declaredContentLength = len.toLong()
    }

    /** Records a declared content length without emitting it; see [setContentLength]. */
    override fun setContentLengthLong(len: Long) {
        declaredContentLength = len
    }

    // ---------------------------------------------------------------------------------------
    // Body — one buffer, reached either as a stream or as a writer, never as both
    // ---------------------------------------------------------------------------------------

    /**
     * The body as a byte stream over the shared buffer.
     *
     * Repeated calls return the same instance, and calling this after [getWriter] throws
     * [IllegalStateException] — both as the specification requires, and the exclusivity is what
     * keeps "was anything written" answerable from one place.
     *
     * The returned stream reports itself permanently ready and refuses [WriteListener] registration:
     * a write listener is a non-blocking write, non-blocking writes require an asynchronous request,
     * and dispatch here is synchronous on the caller's thread by design. Moving a byte of this
     * response onto another thread would leave the permission check without the thread-local host
     * bindings that identify the acting principal.
     */
    override fun getOutputStream(): ServletOutputStream {
        check(printWriter == null) {
            "HostServletResponse.getOutputStream: a writer has already been obtained for this " +
                "response, and the servlet specification allows only one of the two per response"
        }
        servletOutputStream?.let { return it }
        val stream = object : ServletOutputStream() {
            override fun isReady(): Boolean = true

            override fun setWriteListener(writeListener: WriteListener?): Unit =
                throw IllegalStateException(
                    "HostServletResponse.getOutputStream().setWriteListener: non-blocking writes " +
                        "require an asynchronous request, and this response is dispatched " +
                        "synchronously on the calling thread so that the request's thread-local " +
                        "host bindings stay in scope"
                )

            override fun write(b: Int) = sink.write(b)

            override fun write(b: ByteArray, off: Int, len: Int) = sink.write(b, off, len)

            override fun flush() = sink.flush()
        }
        servletOutputStream = stream
        return stream
    }

    /**
     * The body as a character writer over the shared buffer, encoding with [getCharacterEncoding].
     *
     * Repeated calls return the same instance, and calling this after [getOutputStream] throws
     * [IllegalStateException], as the specification requires. The writer does not auto-flush;
     * [toHostResponse] flushes it exactly once so that every character has become a byte before the
     * body is read.
     */
    override fun getWriter(): PrintWriter {
        check(servletOutputStream == null) {
            "HostServletResponse.getWriter: an output stream has already been obtained for this " +
                "response, and the servlet specification allows only one of the two per response"
        }
        printWriter?.let { return it }
        val writer = PrintWriter(OutputStreamWriter(sink, resolvedCharset()), false)
        printWriter = writer
        return writer
    }

    /**
     * Flushes any buffered characters into the body and commits the response.
     *
     * After this, [reset] and [resetBuffer] refuse, which is the specification's contract and the
     * reason a container's buffer size is observable at all.
     */
    override fun flushBuffer() {
        printWriter?.flush()
        servletOutputStream?.flush()
        committed = true
    }

    /**
     * Discards the body written so far, leaving the status and headers alone.
     *
     * Buffered characters are pushed into the buffer before it is cleared, so a writer's pending
     * content is discarded with everything else rather than surviving to a later flush.
     *
     * @throws IllegalStateException if the response has already been committed.
     */
    override fun resetBuffer() {
        check(!committed) {
            "HostServletResponse.resetBuffer: the response is already committed, so its body can " +
                "no longer be discarded"
        }
        discardBufferedContent()
    }

    /**
     * Returns the response to its initial state: no body, no headers, status `200`, the default
     * character encoding, and no stream or writer obtained.
     *
     * Clearing the stream and writer state is required by the specification — obtaining a writer,
     * resetting, and then obtaining an output stream is legal — and it is what lets an exception
     * handler serialize a fresh error body through whichever of the two it prefers.
     *
     * @throws IllegalStateException if the response has already been committed.
     */
    override fun reset() {
        check(!committed) {
            "HostServletResponse.reset: the response is already committed, so its status, headers " +
                "and body can no longer be cleared"
        }
        discardBufferedContent()
        headers.clear()
        statusCode = HttpServletResponse.SC_OK
        characterEncoding = DEFAULT_CHARACTER_ENCODING
        charsetSetExplicitly = false
        declaredContentLength = null
        locale = null
        trailerFields = null
        servletOutputStream = null
        printWriter = null
    }

    /** `true` once [flushBuffer] or [sendError] has committed the response. */
    override fun isCommitted(): Boolean = committed

    /**
     * The buffer size in bytes.
     *
     * Advisory: the buffer is an unbounded in-memory one, so this value never causes an automatic
     * commit. Reporting a plausible size rather than zero matters because a caller may size a write
     * to it, and a zero would make a container-aware caller flush after every chunk.
     */
    override fun getBufferSize(): Int = bufferSize

    /**
     * Records a requested buffer size.
     *
     * @throws IllegalStateException if content has already been written, as the specification
     * requires — at that point the size can no longer be honoured even in principle.
     */
    override fun setBufferSize(size: Int) {
        check(!committed && !wroteAnything) {
            "HostServletResponse.setBufferSize: content has already been written to this " +
                "response, so the buffer size can no longer be changed"
        }
        bufferSize = size
    }

    // ---------------------------------------------------------------------------------------
    // Recorded, but never emitted
    // ---------------------------------------------------------------------------------------

    /**
     * Records the locale, and deliberately does nothing else.
     *
     * A container would also emit `Content-Language` and may adjust the character encoding. Both are
     * suppressed here on purpose: the retained implementation emits no `Content-Language`, and the
     * parity comparison is made over an allow-list, so an extra header is a reported difference
     * rather than a harmless addition. Changing the encoding as a side effect of a locale would be
     * worse still — it could re-label a body whose bytes are already `UTF-8`.
     */
    override fun setLocale(loc: Locale?) {
        locale = loc
    }

    /**
     * The recorded locale, or [Locale.ROOT] when none was set.
     *
     * A fixed, request-independent default is chosen over the JVM's default locale so that no
     * response can vary with the host's configuration. Nothing in this class formats anything
     * locale-sensitively — the HTTP date formatter fixes `Locale.US` explicitly — so the value is
     * reported for completeness rather than consumed.
     */
    override fun getLocale(): Locale = locale ?: Locale.ROOT

    /**
     * Translates a cookie into a `Set-Cookie` header rather than discarding it.
     *
     * No `/api/bookmark` endpoint sets a cookie and the retained stack owns every cookie the
     * instance emits — the session middleware and the browser-id middleware
     * (`src/metabase/server/handler.clj:88,98-104`) — so this is expected never to fire, and the
     * module's tests assert that no response from any of the four operations carries a `Set-Cookie`.
     * It translates rather than drops because a cookie lost without trace is the kind of silent
     * behaviour change a parity gate cannot see.
     *
     * The rendering covers the attributes [Cookie] exposes. `Expires` is deliberately not synthesized
     * from `Max-Age`: only one of the two is needed, and inventing a date would put a value on the
     * wire that no caller asked for.
     */
    override fun addCookie(cookie: Cookie?) {
        val value = cookie?.let(::renderSetCookie) ?: return
        recordHeader(SET_COOKIE_HEADER, value, append = true)
    }

    /**
     * Records a trailer-field supplier; nothing is ever written from it.
     *
     * The seam carries a fully buffered byte body, so there is no chunked stream for a trailer to
     * follow and no point at which one could be emitted.
     */
    override fun setTrailerFields(supplier: Supplier<MutableMap<String, String>>?) {
        trailerFields = supplier
    }

    /**
     * The recorded trailer-field supplier, or a supplier of an empty map when none was set.
     *
     * A non-null supplier is returned so that a caller which does not null-check cannot fail on it;
     * see [setTrailerFields] for why the fields are never written.
     */
    override fun getTrailerFields(): Supplier<MutableMap<String, String>> =
        trailerFields ?: Supplier { mutableMapOf() }

    /**
     * Returns [url] unchanged.
     *
     * URL-encoded sessions do not exist in this application: the retained stack carries the session
     * in a cookie or a header, so there is no session id to rewrite into a link.
     */
    override fun encodeURL(url: String?): String? = url

    /** Returns [url] unchanged, for the reason given in [encodeURL]. */
    override fun encodeRedirectURL(url: String?): String? = url

    // ---------------------------------------------------------------------------------------
    // Refusals and errors
    // ---------------------------------------------------------------------------------------

    /**
     * Records [sc] as the status and commits the response, leaving the body as it stands.
     *
     * The specification's commit check is deliberately not applied, and [setStatus]'s guard is
     * bypassed by writing the field directly. This buffer is unbounded and never commits itself, so a
     * call arriving after a commit can only follow an explicit [flushBuffer]; turning that into a
     * thrown exception -- or into a silently ignored status -- inside the dispatcher would replace a
     * reportable status with a `500` or a stale `200`, which is the opposite of what an error path
     * should do.
     *
     * The module's exception handler is expected to own all four error mappings — the two `400`s, the
     * `403` and the `404` — so this should not normally fire. A silently unregistered exception
     * resolver is the failure this design is most exposed to, which is why the module's tests drive
     * every error path through the production dispatch route rather than around it.
     */
    override fun sendError(sc: Int) {
        statusCode = sc
        committed = true
    }

    /**
     * Records [sc] as the status, replaces the body with [msg] as plain text, and commits.
     *
     * `text/plain` with the raw message and no JSON quoting is exactly the shape the retained stack
     * produces for a status-code-only error: the exception's message becomes the body verbatim
     * (`src/metabase/server/middleware/exceptions.clj:33-38`), and being a `String` it is labelled
     * `text/plain` by the fallback (`src/metabase/server/middleware/misc.clj:36-41`). The message is
     * encoded as `UTF-8` explicitly, matching the label this class emits for every other body.
     *
     * See [sendError] for why this should not normally fire and why no commit check is applied. The
     * status is written to the field directly rather than through [setStatus], and the content type
     * through [putHeader] rather than [recordHeader], for exactly that reason: both of those are
     * commit-guarded, and this method's three effects have to stay indivisible.
     */
    override fun sendError(sc: Int, msg: String?) {
        statusCode = sc
        discardBufferedContent()
        putHeader(CONTENT_TYPE_HEADER, TEXT_PLAIN_CONTENT_TYPE, append = false)
        msg?.takeIf(String::isNotEmpty)?.let { sink.write(it.toByteArray(StandardCharsets.UTF_8)) }
        committed = true
    }

    /**
     * Always throws: no `/api/bookmark` endpoint redirects.
     *
     * The four operations return `200`, `200`, `204` and `204`
     * (`src/metabase/bookmarks/api.clj:37,48,64,80`), and their failure modes are `400`, `403` and
     * `404`. A `3xx` reaching here would mean the module had produced a response the retained
     * implementation cannot produce, and silently emitting it would put a status on the wire that no
     * parity baseline covers — so it fails loudly instead.
     */
    override fun sendRedirect(location: String?) {
        refuseRedirect(location)
    }

    /** Always throws; see [sendRedirect]. */
    override fun sendRedirect(location: String?, clearBuffer: Boolean) {
        refuseRedirect(location)
    }

    /** Always throws; see [sendRedirect]. */
    override fun sendRedirect(location: String?, sc: Int) {
        refuseRedirect(location)
    }

    /** Always throws; see [sendRedirect]. */
    override fun sendRedirect(location: String?, sc: Int, clearBuffer: Boolean) {
        refuseRedirect(location)
    }

    // ---------------------------------------------------------------------------------------
    // Conversion — the frozen output contract
    // ---------------------------------------------------------------------------------------

    /**
     * Converts everything recorded into the [HostResponse] the module returns across the seam.
     *
     * The order is fixed and each step earns its place:
     *
     * 1. flush the writer, so every character has become a byte;
     * 2. take the bytes;
     * 3. `null` when nothing was written, the bytes otherwise — decided by [wroteAnything] rather
     *    than by the status code, which yields `null` for both `204`s naturally while keeping a
     *    legitimately empty JSON array (two bytes) a present body;
     * 4. copy the headers, dropping `Content-Length` and `Transfer-Encoding`, emitting the content
     *    type under exactly [CONTENT_TYPE_HEADER] with its value normalized, and omitting the
     *    content type altogether when there is no body — so that the retained fallback supplies the
     *    same header a null body gets today;
     * 5. the status as recorded, `200` by default.
     *
     * Calling this more than once yields an equivalent value: the flush is idempotent and nothing
     * here mutates the recorded state.
     */
    fun toHostResponse(): HostResponse {
        printWriter?.flush()
        servletOutputStream?.flush()
        val bytes = buffer.toByteArray()
        val body = if (wroteAnything) bytes else null
        val emitted = LinkedHashMap<String, List<String>>(headers.size)
        headers.forEach { (key, field) ->
            when {
                key in DROPPED_HEADER_KEYS -> Unit
                key == CONTENT_TYPE_KEY -> {
                    // `getContentType()` rather than the raw value, so a charset set through
                    // `setCharacterEncoding` is part of what the normalization sees.
                    val effective = getContentType()
                    if (body != null && effective != null) {
                        emitted[CONTENT_TYPE_HEADER] = listOf(normalizeContentType(effective))
                    }
                }
                else -> emitted[field.name] = field.values.toList()
            }
        }
        return HostResponse(statusCode, emitted, body)
    }

    // ---------------------------------------------------------------------------------------
    // Read-only capture, for the module that owns dispatch
    // ---------------------------------------------------------------------------------------

    /** The status recorded so far, before any conversion; `200` if nothing set one. */
    val capturedStatus: Int get() = statusCode

    /**
     * `true` when a byte or character actually reached the body.
     *
     * This is the distinction between a `204` and an empty entity, so it is exposed rather than
     * inferred from a converted body.
     */
    val wroteBody: Boolean get() = wroteAnything

    /**
     * Every header exactly as recorded — original casing, insertion order, nothing dropped and
     * nothing normalized.
     *
     * Deliberately the *un*-normalized view: [toHostResponse] is what applies the emission rules,
     * and a caller inspecting what Spring set needs to see what Spring set. The map and its lists
     * are copies.
     */
    fun capturedHeaders(): Map<String, List<String>> {
        val snapshot = LinkedHashMap<String, List<String>>(headers.size)
        headers.values.forEach { field -> snapshot[field.name] = field.values.toList() }
        return snapshot
    }

    // ---------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------

    /** The lookup key for a header name: lower-cased, so lookups are case-insensitive. */
    private fun headerKey(name: String): String = name.lowercase(Locale.ROOT)

    /** `true` when [name] names the content type, whatever its casing. */
    private fun isContentTypeHeader(name: String): Boolean = headerKey(name) == CONTENT_TYPE_KEY

    /**
     * Records [value] under [name], appending to or replacing the values already recorded, unless the
     * response is committed.
     *
     * The guard lives here as well as on the two public setters, and the redundancy is deliberate:
     * this is the single choke point every header-writing path funnels through, so a future caller
     * added above it inherits the rule instead of having to remember it. What it must **not** catch is
     * the error path, which is why [putHeader] exists.
     */
    private fun recordHeader(name: String, value: String, append: Boolean) {
        if (committed) {
            return
        }
        putHeader(name, value, append)
    }

    /**
     * Writes a header with no commit check at all.
     *
     * One caller: `sendError(sc, msg)`. That method documents, at its own definition, why it applies no
     * commit check -- turning a post-commit error report into a thrown exception inside the dispatcher
     * would replace a reportable status with a `500` -- and it writes a status, a body and a
     * `text/plain` content type as one indivisible act. Routing its header through [recordHeader] would
     * have left that act half-applied after a commit: the status and the body replaced, the label on
     * them silently dropped. Splitting the primitive keeps the guard on every ordinary path and keeps
     * the error path's documented behaviour exactly as it was.
     */
    private fun putHeader(name: String, value: String, append: Boolean) {
        val field = headers.getOrPut(headerKey(name)) { HeaderField(name) }
        if (!append) {
            field.values.clear()
        }
        field.values.add(value)
    }

    /** Shared by both [setCharacterEncoding] arities; see the `String` one for the contract. */
    private fun applyCharacterEncoding(encoding: String?) {
        if (committed || printWriter != null) {
            return
        }
        characterEncoding = encoding ?: DEFAULT_CHARACTER_ENCODING
        charsetSetExplicitly = encoding != null
    }

    /**
     * The character set a writer encodes with.
     *
     * An unusable name falls back to `UTF-8` rather than propagating a
     * [java.nio.charset.IllegalCharsetNameException] out of [getWriter]: the fallback is the label
     * this class emits anyway, and failing a whole response over a charset name no caller in this
     * module ever sets would trade a served response for a `500`.
     */
    private fun resolvedCharset(): Charset =
        try {
            Charset.forName(characterEncoding)
        } catch (_: IllegalCharsetNameException) {
            StandardCharsets.UTF_8
        } catch (_: UnsupportedCharsetException) {
            StandardCharsets.UTF_8
        }

    /**
     * Pushes any buffered characters into the buffer and then empties it.
     *
     * Flushing before clearing is what makes a writer's pending content actually disappear: left
     * unflushed it would survive in the writer and reach the body at the next flush, which is the
     * subtle way a discarded body comes back.
     */
    private fun discardBufferedContent() {
        printWriter?.flush()
        buffer.reset()
        wroteAnything = false
    }

    /**
     * Applies the emission table in the class documentation to a recorded content type.
     *
     * Any JSON media type — `application/json`, a `+json` structured suffix, or a `json` subtype —
     * becomes the one literal the retained stack emits, and `text/plain` with any charset becomes
     * the bare literal, because that is what a `String` body is labelled with and no charset
     * parameter appears there. Anything else is passed through untouched; the module's tests assert
     * that across all four operations and every error path only the two literals and absence occur,
     * so the pass-through is a safety net rather than a behaviour anybody relies on.
     */
    private fun normalizeContentType(value: String): String {
        val mediaType = value.substringBefore(';').trim().lowercase(Locale.ROOT)
        val subtype = mediaType.substringAfter('/', "")
        return when {
            mediaType == JSON_MEDIA_TYPE || subtype == JSON_SUBTYPE ||
                subtype.endsWith(JSON_STRUCTURED_SUFFIX) -> JSON_CONTENT_TYPE
            mediaType == TEXT_PLAIN_CONTENT_TYPE -> TEXT_PLAIN_CONTENT_TYPE
            else -> value
        }
    }

    /**
     * The value of a `charset` parameter in a content type, or `null` when it carries none.
     *
     * Parameter names are case-insensitive and the value may be quoted, so both are handled; the
     * value itself is returned with its own casing intact, because a charset name is what the caller
     * will read back from [getCharacterEncoding].
     */
    private fun charsetParameterOf(contentType: String): String? =
        contentType.split(';')
            .drop(1)
            .asSequence()
            .map(String::trim)
            .firstOrNull { it.substringBefore('=').trim().lowercase(Locale.ROOT) == CHARSET_PARAMETER }
            ?.substringAfter('=', "")
            ?.trim()
            ?.trim('"')
            ?.takeIf(String::isNotEmpty)

    /** Formats epoch milliseconds as an RFC 1123 HTTP date in GMT. */
    private fun formatHttpDate(epochMillis: Long): String =
        HTTP_DATE_FORMATTER.format(Instant.ofEpochMilli(epochMillis))

    /** Renders a cookie as a `Set-Cookie` value; see [addCookie]. */
    private fun renderSetCookie(cookie: Cookie): String = buildString {
        append(cookie.name).append('=').append(cookie.value.orEmpty())
        cookie.path?.let { append("; Path=").append(it) }
        cookie.domain?.let { append("; Domain=").append(it) }
        if (cookie.maxAge >= 0) {
            append("; Max-Age=").append(cookie.maxAge)
        }
        cookie.attributes.forEach { (name, value) ->
            append("; ").append(name)
            if (!value.isNullOrEmpty()) {
                append('=').append(value)
            }
        }
        if (cookie.secure) {
            append("; Secure")
        }
        if (cookie.isHttpOnly) {
            append("; HttpOnly")
        }
    }

    /** The single refusal shared by all four redirect arities; see [sendRedirect]. */
    private fun refuseRedirect(location: String?): Nothing =
        throw UnsupportedOperationException(
            "HostServletResponse.sendRedirect: no /api/bookmark endpoint redirects, so a redirect " +
                "to '" + location.orEmpty() + "' would be a response the retained implementation " +
                "cannot produce and no parity baseline covers"
        )

    companion object {

        /**
         * The content-type header name, spelled exactly as the retained fallback matches it
         * (`src/metabase/server/middleware/misc.clj:36-41`). The match is case-sensitive, so this
         * casing is load-bearing rather than cosmetic.
         */
        const val CONTENT_TYPE_HEADER: String = "Content-Type"

        /**
         * The one JSON content type the retained stack emits
         * (`src/metabase/server/middleware/json.clj:67`,
         * `src/metabase/server/middleware/misc.clj:41`). The charset parameter's spelling, casing
         * and position are all reproduced verbatim.
         */
        const val JSON_CONTENT_TYPE: String = "application/json; charset=utf-8"

        /**
         * The content type the retained stack gives a plain-string body
         * (`src/metabase/server/middleware/misc.clj:40`) — with no charset parameter, exactly as
         * written there.
         *
         * Because the label names no charset, the encoding of a plain-text body is decided by
         * whatever wrote it, not by this class: a message written through [getWriter] is `UTF-8`,
         * while a Spring `StringHttpMessageConverter` at its default encodes `ISO-8859-1`. The four
         * error messages the module produces are ASCII, so the two agree today. For a localized
         * message that is not, the captured baseline of the retained response is the authority — it
         * is a converter and exception-handler decision, and this class only carries the bytes it is
         * given.
         */
        const val TEXT_PLAIN_CONTENT_TYPE: String = "text/plain"

        /** The default response character encoding; see the property of the same name. */
        const val DEFAULT_CHARACTER_ENCODING: String = "UTF-8"

        /** The advisory buffer size, and the buffer's initial capacity. */
        const val DEFAULT_BUFFER_SIZE: Int = 8192

        /** Lower-cased lookup key for the content type. */
        private const val CONTENT_TYPE_KEY: String = "content-type"

        /** The header name used when a cookie has to be translated rather than dropped. */
        private const val SET_COOKIE_HEADER: String = "Set-Cookie"

        /** The content-type parameter naming a character set, matched case-insensitively. */
        private const val CHARSET_PARAMETER: String = "charset"

        private const val JSON_MEDIA_TYPE: String = "application/json"
        private const val JSON_SUBTYPE: String = "json"
        private const val JSON_STRUCTURED_SUFFIX: String = "+json"

        /**
         * Header keys never emitted: the container derives both from the body, and a value carried
         * from here would either duplicate or contradict it. See the class documentation.
         */
        private val DROPPED_HEADER_KEYS: Set<String> = setOf("content-length", "transfer-encoding")

        /**
         * RFC 1123 HTTP-date, two-digit day of month, literal `GMT`, `Locale.US`.
         *
         * Built explicitly rather than taken from [DateTimeFormatter.RFC_1123_DATE_TIME], which
         * renders a single-digit day of month without a leading zero and so does not match the
         * fixed-width form HTTP specifies. Immutable and thread-safe, which is why the only static
         * member of this class is allowed to exist.
         */
        private val HTTP_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                .withZone(ZoneOffset.UTC)
    }
}
