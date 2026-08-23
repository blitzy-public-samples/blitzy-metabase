package metabase.bookmarks.servlet

import jakarta.servlet.DispatcherType
import jakarta.servlet.Filter
import jakarta.servlet.FilterRegistration
import jakarta.servlet.MultipartConfigElement
import jakarta.servlet.Registration
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.Servlet
import jakarta.servlet.ServletConfig
import jakarta.servlet.ServletContext
import jakarta.servlet.ServletContextEvent
import jakarta.servlet.ServletContextListener
import jakarta.servlet.ServletException
import jakarta.servlet.ServletRegistration
import jakarta.servlet.ServletSecurityElement
import jakarta.servlet.SessionCookieConfig
import jakarta.servlet.SessionTrackingMode
import jakarta.servlet.descriptor.JspConfigDescriptor
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.EnumSet
import java.util.Enumeration
import java.util.EventListener
import java.util.concurrent.ConcurrentHashMap

/**
 * The minimal, honest [ServletContext] the container-free Spring Boot bootstrap of this module
 * refreshes against.
 *
 * ## Why this class exists at all
 *
 * This module runs a *real* Spring Boot application — `SpringApplication` with
 * `WebApplicationType.SERVLET`, so that `DispatcherServletAutoConfiguration`,
 * `WebMvcAutoConfiguration`, `JacksonAutoConfiguration` and `ValidationAutoConfiguration` all
 * apply — but it binds **no port**. It is dispatched by calling
 * `DispatcherServlet.service(request, response)` directly, on the caller's thread, from inside
 * the retained Ring stack. Boot's servlet-web lifecycle nevertheless insists on a
 * `ServletWebServerFactory` and, through it, on a `ServletContext` that the registered
 * `ServletContextInitializer` beans can be run against.
 *
 * This class is that `ServletContext`. It is a faithful **recorder**, not a container: it holds
 * attributes, context init parameters, servlet registrations, filter registrations and listeners,
 * and it resolves resources and classes from the module's own class loader. It routes nothing,
 * schedules nothing, opens no socket and starts no thread.
 *
 * ## The one hard rule: this class never initializes a servlet
 *
 * In a real container, `addServlet(...)` plus a non-negative `load-on-startup` makes the container
 * call `Servlet.init(ServletConfig)`. This context deliberately does **not**: [addServlet] records
 * the registration and returns, and nothing here ever touches [Servlet.init]. That matters because
 * without `init` a `DispatcherServlet` never reaches `initServletBean()` ->
 * `initWebApplicationContext()` -> `onRefresh()` -> `initStrategies()`, so its handler mappings,
 * handler adapters and handler exception resolvers all stay null and the first request fails
 * obscurely inside `service()`.
 *
 * Exactly one place performs that initialization — the `WebServer` returned by this module's no-op
 * web-server factory, in its `start()` — and this class's job is to make that possible by recording
 * every registration faithfully and exposing it. The module handler's own `init` afterwards only
 * *verifies* the outcome; it does not initialize either. Concretely, the lifecycle owner can:
 *
 *  1. call [fireContextInitialized] so any recorded [ServletContextListener] sees
 *     `contextInitialized` before servlet initialization, then
 *  2. walk [recordedServlets] in registration order and, for each entry whose
 *     [RecordedServletRegistration.servlet] is non-null, call
 *     `servlet.init(registration)` — the registration is itself a [ServletConfig] bound to this
 *     context, which is why no separate config object has to be invented, and
 *  3. call [fireContextDestroyed] on `stop()`.
 *
 * ## Servlet API level
 *
 * Compiled against Jakarta Servlet 6.1.0, which is packaged **inside** this module's shaded
 * artifact and loaded child-first. The parent class path carries a different, older Jakarta Servlet
 * in the same packages for the retained Jetty stack; the two coexist only because
 * `jakarta.servlet` delegates child-first. That is also why these servlet adapters live in this
 * module and not in the interop facade module: the facade cannot even name a Servlet 6.1 type.
 *
 * The four long-deprecated members Servlet 6.0 removed (`getServlet`, `getServlets`,
 * `getServletNames` and the two-argument `log(Exception, String)`) are absent from the 6.1
 * interface and are therefore absent here. The two `Charset`-taking character-encoding setters are
 * `default` methods on the interface that delegate to their `String` counterparts, which this class
 * implements, so they are inherited rather than overridden.
 *
 * ## Threading and lifecycle
 *
 * Registration happens once, on the thread running the Spring bootstrap, and is complete before the
 * first request. Attribute reads and writes can happen later on a request thread — Spring's
 * `FrameworkServlet` publishes its web application context as a context attribute during `init` —
 * so attributes are held in a [ConcurrentHashMap] and every enumeration is a snapshot. Registration
 * state is held in insertion-ordered maps guarded by one monitor, so a registration made during
 * refresh is safely visible to the lifecycle owner that reads it afterwards.
 *
 * No request-scoped state is held here. Exactly one instance exists per module context.
 *
 * ## What this class deliberately refuses, and how
 *
 * Where the servlet specification defines `null` as the answer for "nothing here" — no real path,
 * unknown MIME type, no resource listing, no cross-context access, no JSP descriptor, no request
 * dispatcher — this class returns `null` and says why on the member. Where a `null` would instead
 * hide a misconfiguration, it throws [UnsupportedOperationException] naming the class, the member
 * and the reason. Nothing here returns a plausible-looking wrong value.
 *
 * @param moduleClassLoader the loader used for [getClassLoader], for resource lookup and for the
 *   reflective `createServlet` / `createFilter` / `createListener` contract. Defaults to the loader
 *   that loaded this class, which — because this class ships inside the shaded module artifact — is
 *   the module's own child-first loader at runtime. The parameter exists so a test can construct
 *   this context against a loader of its choosing.
 */
// The function count is fixed by the servlet API, not by this class's design: the context
// interface declares 58 abstract members and every one of them has to be answered. Splitting the
// class would not reduce the count, it would only move members behind delegation that the interface
// still requires here. Suppressed on this declaration alone, with the rule named, exactly as the
// facade module does for its own unavoidable finding — nothing is added to the generated
// configuration, so no other file's analysis is weakened.
@Suppress("TooManyFunctions")
class StubServletContext @JvmOverloads constructor(
    private val moduleClassLoader: ClassLoader = DEFAULT_CLASS_LOADER,
) : ServletContext {

    // -----------------------------------------------------------------------------------
    // Backing state
    //
    // Field names avoid the JVM getter names of the interface members they support
    // (`servletsByName`, not `servletRegistrations`), because a Kotlin property's generated
    // accessor would otherwise clash with the override of the same signature.
    // -----------------------------------------------------------------------------------

    /** Context attributes. Concurrent because Spring writes one during servlet initialization. */
    private val attributes = ConcurrentHashMap<String, Any>()

    /** Guards every registration structure below, so refresh-time writes publish safely. */
    private val registrationMonitor = Any()

    /** Context init parameters, in the order they were set. */
    private val contextInitParameters = LinkedHashMap<String, String>()

    /** Servlet registrations, keyed by servlet name, in registration order. */
    private val servletsByName = LinkedHashMap<String, RecordedServletRegistration>()

    /** Filter registrations, keyed by filter name, in registration order. */
    private val filtersByName = LinkedHashMap<String, RecordedFilterRegistration>()

    /** Every listener handed to one of the `addListener` members, in registration order. */
    private val registeredListeners = ArrayList<EventListener>()

    /** Role names passed to [declareRoles]. Recorded for inspection and never enforced here. */
    private val securityRoles = LinkedHashSet<String>()

    /** Session cookie configuration. Never null, which is what keeps Spring from tripping on it. */
    private val cookieConfig: SessionCookieConfig = StubSessionCookieConfig()

    @Volatile
    private var requestEncoding: String = CHARACTER_ENCODING

    @Volatile
    private var responseEncoding: String = CHARACTER_ENCODING

    @Volatile
    private var sessionTimeoutMinutes: Int = NO_SESSION_TIMEOUT

    @Volatile
    private var effectiveTrackingModes: Set<SessionTrackingMode> = DEFAULT_SESSION_TRACKING_MODES

    init {
        // The specification requires a container to publish a writable temporary directory under
        // ServletContext.TEMPDIR, and Spring utilities read that attribute directly and raise an
        // IllegalStateException when it is missing. Publishing the JVM temporary directory is
        // honest and cheap: it is a real, writable directory. It is deliberately the shared JVM
        // directory rather than a freshly created per-context one, so constructing this object has
        // no filesystem side effect; nothing in this module writes there.
        attributes[ServletContext.TEMPDIR] = File(System.getProperty(TEMP_DIRECTORY_PROPERTY, "."))
    }

    // -----------------------------------------------------------------------------------
    // The recorded inventory — the reason this class is a recorder rather than a no-op
    // -----------------------------------------------------------------------------------

    /**
     * Every servlet registration, in registration order.
     *
     * This is the list the lifecycle owner walks to initialize servlets. Each entry carries the
     * servlet name, the [Servlet] instance, the init-parameter map, the URL mappings and the
     * `loadOnStartup` value exactly as the registering code set them.
     *
     * Returns an immutable snapshot, not the backing collection: a caller iterating it while
     * another registration arrives cannot observe a partially mutated structure.
     */
    val recordedServlets: List<RecordedServletRegistration>
        get() = synchronized(registrationMonitor) { servletsByName.values.toList() }

    /**
     * The same registrations keyed by servlet name, in registration order.
     *
     * Provided for the common lookup — the dispatcher servlet is registered under a known name —
     * so a caller does not have to scan [recordedServlets]. Immutable snapshot.
     */
    val recordedServletsByName: Map<String, RecordedServletRegistration>
        get() = synchronized(registrationMonitor) { LinkedHashMap(servletsByName) }

    /**
     * Every filter registration, in registration order.
     *
     * **Recorded filters are never invoked.** This module dispatches straight into
     * `DispatcherServlet.service(...)` with no filter chain, so nothing here builds or runs one.
     * That is intentional and harmless for this module: the only request body any endpoint accepts
     * is JSON, so form-content filtering is irrelevant, and Spring's `FrameworkServlet` establishes
     * the request and locale context holders itself inside `processRequest`. Recording them is what
     * keeps Boot's `FilterRegistrationBean` contributions — character encoding, form content,
     * request context and friends — from failing context refresh at `addFilter`.
     *
     * Immutable snapshot.
     */
    val recordedFilters: List<RecordedFilterRegistration>
        get() = synchronized(registrationMonitor) { filtersByName.values.toList() }

    /**
     * Every listener handed to one of the `addListener` members, in registration order.
     *
     * Immutable snapshot. This context never dispatches an event to a recorded listener of its own
     * accord; see [fireContextInitialized] for the one place events are fired, and by whom.
     */
    val recordedListeners: List<EventListener>
        get() = synchronized(registrationMonitor) { registeredListeners.toList() }

    /**
     * The recorded listeners that are [ServletContextListener]s, in registration order.
     *
     * In practice this list is **empty**: none of the auto-configurations this module enables
     * registers a `ServletContextListener`. It is exposed as defence against a silent gap rather
     * than as an active path — if a future dependency does register one, the lifecycle owner can
     * honour it through [fireContextInitialized] and [fireContextDestroyed] instead of dropping it
     * on the floor without a trace.
     */
    val recordedServletContextListeners: List<ServletContextListener>
        get() = recordedListeners.filterIsInstance<ServletContextListener>()

    /** Role names passed to [declareRoles], in declaration order. Immutable snapshot. */
    val declaredSecurityRoles: Set<String>
        get() = synchronized(registrationMonitor) { LinkedHashSet(securityRoles) }

    /**
     * Fires `contextInitialized` on every recorded [ServletContextListener], in registration order.
     *
     * Intended for the single lifecycle owner — the no-op web server's `start()` — to call once,
     * **before** it initializes servlets, which is the order a real container uses. This class never
     * calls it itself; that is what keeps "exactly one place drives the lifecycle" true.
     *
     * Exceptions from a listener are allowed to propagate: a listener that cannot initialize is a
     * broken context, and failing at start-up is strictly better than failing mid-request.
     */
    fun fireContextInitialized() {
        val event = ServletContextEvent(this)
        recordedServletContextListeners.forEach { listener -> listener.contextInitialized(event) }
    }

    /**
     * Fires `contextDestroyed` on every recorded [ServletContextListener] in **reverse**
     * registration order, as the specification requires.
     *
     * Intended for the single lifecycle owner's `stop()`, after servlets have been destroyed.
     * Exceptions propagate, for the same reason as in [fireContextInitialized].
     */
    fun fireContextDestroyed() {
        val event = ServletContextEvent(this)
        recordedServletContextListeners.asReversed().forEach { listener ->
            listener.contextDestroyed(event)
        }
    }

    // -----------------------------------------------------------------------------------
    // Identity and version
    // -----------------------------------------------------------------------------------

    /**
     * The empty string, deliberately — **not** `"/"`.
     *
     * The retained router splits the incoming path on its first segment and rewrites the remainder
     * before this module ever sees the request, so the module behaves exactly like a servlet mapped
     * at the context root: it receives `"/"`, `"/card/42"`, `"/ordering"`. The request adapter's
     * path model is built on that, and Spring's own path helpers subtract `getContextPath()` from a
     * request URI — a `"/"` here would make every mapping miss by one character and turn all four
     * routes into 404s.
     */
    override fun getContextPath(): String = CONTEXT_PATH

    /** Servlet specification major version this context implements: [SERVLET_MAJOR_VERSION]. */
    override fun getMajorVersion(): Int = SERVLET_MAJOR_VERSION

    /** Servlet specification minor version this context implements: [SERVLET_MINOR_VERSION]. */
    override fun getMinorVersion(): Int = SERVLET_MINOR_VERSION

    /**
     * The effective version equals the implemented version: there is no deployment descriptor, so
     * nothing can declare a lower level than the API this context is compiled against.
     */
    override fun getEffectiveMajorVersion(): Int = SERVLET_MAJOR_VERSION

    /** See [getEffectiveMajorVersion]. */
    override fun getEffectiveMinorVersion(): Int = SERVLET_MINOR_VERSION

    /** A stable name identifying this module's context. Never null, so log output stays readable. */
    override fun getServletContextName(): String = SERVLET_CONTEXT_NAME

    /**
     * A stable string identifying this module host rather than a servlet container, because there
     * is no container: nothing binds a port and nothing routes. Reported verbatim so a support log
     * naming it cannot be mistaken for a real container's banner.
     */
    override fun getServerInfo(): String = SERVER_INFO

    /**
     * A stable logical server name. There is one logical host — the Metabase JVM this module is
     * loaded into — so a constant is both honest and stable across restarts.
     */
    override fun getVirtualServerName(): String = VIRTUAL_SERVER_NAME

    // -----------------------------------------------------------------------------------
    // Attributes
    //
    // Mandatory, not decorative: Spring reads the root web application context out of a context
    // attribute during servlet initialization and, when context publication is enabled, writes its
    // own context back under a derived attribute name. A read for an absent name must return null
    // rather than throw.
    // -----------------------------------------------------------------------------------

    /** The attribute value, or `null` when no attribute is bound under [name]. */
    override fun getAttribute(name: String): Any? = attributes[name]

    /**
     * A snapshot enumeration of the bound attribute names.
     *
     * The keys are copied before the enumeration is built, so a concurrent write cannot surprise a
     * caller part-way through iteration.
     */
    override fun getAttributeNames(): Enumeration<String> =
        Collections.enumeration(attributes.keys.toList())

    /**
     * Binds [value] under [name], or removes the binding when [value] is `null`.
     *
     * Removal-on-null is what the specification requires, and it is also forced by the concurrent
     * map underneath, which rejects null values outright.
     *
     * A real container would notify any registered `ServletContextAttributeListener` here. This
     * context does not: it records listeners without dispatching to them (see [recordedListeners]),
     * and no auto-configuration this module enables registers an attribute listener.
     */
    override fun setAttribute(name: String, value: Any?) {
        if (value == null) {
            attributes.remove(name)
        } else {
            attributes[name] = value
        }
    }

    /** Removes any binding under [name]. A no-op when nothing is bound. */
    override fun removeAttribute(name: String) {
        attributes.remove(name)
    }

    // -----------------------------------------------------------------------------------
    // Context init parameters
    //
    // Spring's servlet environment builds a property source over these during refresh, so the
    // enumeration has to work even though this module sets none.
    // -----------------------------------------------------------------------------------

    /** The init parameter value, or `null` when unset. */
    override fun getInitParameter(name: String): String? =
        synchronized(registrationMonitor) { contextInitParameters[name] }

    /** A snapshot enumeration of the init parameter names, in the order they were set. */
    override fun getInitParameterNames(): Enumeration<String> =
        synchronized(registrationMonitor) {
            Collections.enumeration(contextInitParameters.keys.toList())
        }

    /**
     * Sets a context init parameter.
     *
     * @return `true` when the parameter was set, `false` when a parameter of that name already
     *   exists — the specification's contract, which callers use to detect a conflicting
     *   contribution. Existing values are never overwritten.
     */
    override fun setInitParameter(name: String, value: String): Boolean =
        synchronized(registrationMonitor) {
            if (contextInitParameters.containsKey(name)) {
                false
            } else {
                contextInitParameters[name] = value
                true
            }
        }

    // -----------------------------------------------------------------------------------
    // Character encoding
    //
    // Load-bearing rather than cosmetic. Servlet 6.1 makes the context-configured response
    // encoding the container default, and the response adapter relies on UTF-8 being that default
    // so it can emit the retained stack's exact JSON content-type label, charset included.
    // -----------------------------------------------------------------------------------

    /** The configured request character encoding. Defaults to [CHARACTER_ENCODING]. */
    override fun getRequestCharacterEncoding(): String = requestEncoding

    /**
     * Records the request character encoding.
     *
     * A `null` or blank value resets the encoding to [CHARACTER_ENCODING] rather than leaving the
     * context without one, because "no default encoding" is not a state any part of this module is
     * prepared for. Nothing in this module calls this member; it exists so a caller that does is
     * honoured rather than silently ignored.
     */
    override fun setRequestCharacterEncoding(encoding: String?) {
        requestEncoding = encoding?.takeIf { it.isNotBlank() } ?: CHARACTER_ENCODING
    }

    /** The configured response character encoding. Defaults to [CHARACTER_ENCODING]. */
    override fun getResponseCharacterEncoding(): String = responseEncoding

    /** Records the response character encoding. See [setRequestCharacterEncoding] for the null contract. */
    override fun setResponseCharacterEncoding(encoding: String?) {
        responseEncoding = encoding?.takeIf { it.isNotBlank() } ?: CHARACTER_ENCODING
    }

    // -----------------------------------------------------------------------------------
    // Sessions
    //
    // This module has no sessions: identity arrives already resolved on the request thread from the
    // retained stack, and nothing here creates an HTTP session. The members below still have to be
    // truthful, because a null session cookie configuration is a latent NullPointerException inside
    // Spring — precisely the obscure failure this class exists to prevent.
    // -----------------------------------------------------------------------------------

    /** A never-null, minimal session cookie configuration. The same instance for the context's life. */
    override fun getSessionCookieConfig(): SessionCookieConfig = cookieConfig

    /** Cookie tracking, the only mode this context supports. Immutable single-element set. */
    override fun getDefaultSessionTrackingModes(): Set<SessionTrackingMode> =
        DEFAULT_SESSION_TRACKING_MODES

    /** The modes last recorded by [setSessionTrackingModes], or [getDefaultSessionTrackingModes]. */
    override fun getEffectiveSessionTrackingModes(): Set<SessionTrackingMode> =
        effectiveTrackingModes

    /**
     * Records the session tracking modes.
     *
     * @throws IllegalArgumentException when [sessionTrackingModes] names a mode this context does
     *   not support. Only cookie tracking is supported — there is no URL rewriting and no TLS
     *   session state to key on — and the specification requires an unsupported mode to be
     *   rejected rather than quietly accepted, which would leave a caller believing it had
     *   configured behaviour that does not exist.
     */
    override fun setSessionTrackingModes(sessionTrackingModes: Set<SessionTrackingMode>) {
        val unsupported = sessionTrackingModes - DEFAULT_SESSION_TRACKING_MODES
        require(unsupported.isEmpty()) {
            "StubServletContext.setSessionTrackingModes: unsupported session tracking mode(s) " +
                "$unsupported. This module host supports only $DEFAULT_SESSION_TRACKING_MODES; it " +
                "creates no session and rewrites no URL."
        }
        effectiveTrackingModes = Collections.unmodifiableSet(LinkedHashSet(sessionTrackingModes))
    }

    /**
     * The configured session timeout in minutes. [NO_SESSION_TIMEOUT] — the specification's "never
     * times out" — because this module creates no session for a timeout to apply to.
     */
    override fun getSessionTimeout(): Int = sessionTimeoutMinutes

    /** Records the session timeout in minutes. Recorded faithfully; nothing here consumes it. */
    override fun setSessionTimeout(sessionTimeout: Int) {
        sessionTimeoutMinutes = sessionTimeout
    }

    // -----------------------------------------------------------------------------------
    // Logging
    //
    // Routed to SLF4J and nothing else. The SLF4J API delegates to the parent class loader
    // precisely so this module's log records reach the host's logging provider instead of a second,
    // invisible backend inside the shaded artifact.
    // -----------------------------------------------------------------------------------

    /**
     * Writes [msg] to this module's logger at info level.
     *
     * Callers are Spring and the servlet API, whose messages are lifecycle statements. No request
     * data can appear here: this object never sees a request, a header or a body.
     */
    override fun log(msg: String) {
        LOGGER.info(msg)
    }

    /** Writes [message] and [throwable] to this module's logger at error level. See [log]. */
    override fun log(message: String, throwable: Throwable) {
        LOGGER.error(message, throwable)
    }

    // -----------------------------------------------------------------------------------
    // Class loader and resources
    //
    // This is the half of child-first loading that `loadClass` delegation does not cover. Spring's
    // resource loading and the bean-validation provider lookup both consult a class loader by hand,
    // and the request thread arrives carrying the parent one — so a context that answered with the
    // parent loader here would make the module's own `application.properties` and its validation
    // provider invisible, during refresh and during dispatch alike.
    // -----------------------------------------------------------------------------------

    /**
     * The module's own class loader.
     *
     * At runtime this is the child-first loader that loaded this class out of the shaded module
     * artifact, which is exactly what callers need: types and resources resolve from the module
     * first and fall back to the host only for the packages that are deliberately shared.
     */
    override fun getClassLoader(): ClassLoader = moduleClassLoader

    /**
     * Resolves a servlet-context resource path against [getClassLoader].
     *
     * At most one leading `/` is stripped, so both the specification's absolute form and a bare
     * class-path-relative name resolve to the same resource. Returns `null` when the resource does
     * not exist, which is the specification's answer and what Spring's resource abstraction
     * expects; it never throws for a missing resource.
     */
    override fun getResource(path: String?): URL? =
        normaliseResourcePath(path)?.let { moduleClassLoader.getResource(it) }

    /**
     * Opens a servlet-context resource for reading, or returns `null` when it does not exist.
     *
     * Path handling matches [getResource]. This is the member the packaging tests use to prove that
     * the module's own `application.properties` resolves from the child loader both while the
     * context is initializing and while a request is being dispatched.
     */
    override fun getResourceAsStream(path: String?): InputStream? =
        normaliseResourcePath(path)?.let { moduleClassLoader.getResourceAsStream(it) }

    /**
     * Always `null`: there is no document root to enumerate.
     *
     * `null` is the specification's answer for "no resources at that path" and Spring's resource
     * pattern resolver checks for it explicitly, so refusing with an exception here would break
     * resource resolution for no gain. Nothing in this module resolves a resource by pattern.
     */
    override fun getResourcePaths(path: String?): Set<String>? = null

    /**
     * Always `null`: no MIME type mapping exists.
     *
     * `null` is the specification's answer for "unknown", and every response this module produces
     * sets its own content type explicitly rather than asking the context to guess one.
     */
    override fun getMimeType(file: String?): String? = null

    /**
     * Always `null`: there is no filesystem document root, so no context path maps to a real path.
     *
     * `null` is precisely what the specification prescribes for that situation, and callers that
     * ask are required to handle it.
     */
    override fun getRealPath(path: String?): String? = null

    /**
     * Always `null`: no deployment descriptor exists, so there is no JSP configuration to describe.
     */
    override fun getJspConfigDescriptor(): JspConfigDescriptor? = null

    /**
     * Always `null`: this host has exactly one context and no cross-context access.
     *
     * `null` is the specification's answer both for an unknown context and for a container that
     * refuses cross-context access, so no caller can be misled by it.
     */
    override fun getContext(uripath: String?): ServletContext? = null

    /**
     * Always `null`: this context owns no dispatch infrastructure.
     *
     * `null` rather than a throw is deliberate. Spring probes for a dispatcher in a few places and
     * treats `null` as "unavailable", degrading gracefully; a throw would surface as a 500 from a
     * capability nothing in this module needs. Requests reach the dispatcher servlet by a direct
     * `service(...)` call from the module handler, never by forwarding or including.
     */
    override fun getRequestDispatcher(path: String?): RequestDispatcher? = null

    /** Always `null`, for the same reason as [getRequestDispatcher]. */
    override fun getNamedDispatcher(name: String?): RequestDispatcher? = null

    /**
     * Records the declared role names and does nothing else.
     *
     * Recording rather than refusing, because a caller declaring a role is making a statement, not
     * requesting an action, and a throw would fail context refresh over a statement this module has
     * no use for. Recording rather than enforcing, because authorization for this module is decided
     * by the host boundary facade on the retained side and is never re-implemented here — a role
     * check invented in this class would be a permission bug wearing a security control's clothes.
     * [declaredSecurityRoles] exposes what was declared.
     */
    override fun declareRoles(vararg roleNames: String) {
        synchronized(registrationMonitor) { securityRoles.addAll(roleNames) }
    }

    /**
     * Always throws: there is no JSP engine in this module, and never will be.
     *
     * This is the one registration member that refuses rather than records. A `null` return is
     * legal in the specification for a name clash, so returning `null` would be read as "that name
     * is taken" and would hide the real problem — a misconfiguration that expects JSP support from
     * a JSON-only module.
     *
     * @throws UnsupportedOperationException always.
     */
    override fun addJspFile(servletName: String?, jspFile: String?): ServletRegistration.Dynamic =
        throw UnsupportedOperationException(
            "StubServletContext.addJspFile is not supported: this module host has no JSP engine " +
                "and serves JSON only. Requested servlet name '$servletName'."
        )

    /**
     * Strips at most one leading `/` and rejects a null or effectively empty path.
     *
     * A class loader treats a leading `/` as part of the name and would never find the resource, so
     * the strip is what makes a specification-shaped absolute path work. Returning `null` for an
     * empty result keeps a bare `"/"` from being turned into a class-path root lookup whose meaning
     * differs between a directory and a jar.
     */
    private fun normaliseResourcePath(path: String?): String? {
        val candidate = path?.removePrefix(RESOURCE_PATH_SEPARATOR)
        return candidate?.takeIf { it.isNotEmpty() }
    }

    // -----------------------------------------------------------------------------------
    // Servlet registration
    //
    // The path that matters most. Boot's dispatcher-servlet registration bean uses the
    // instance-taking arity, then sets the load-on-startup value, the URL mappings, the async flag
    // and any multipart configuration on the returned handle. Every one of those is recorded, and
    // NONE of them causes this class to initialize the servlet.
    // -----------------------------------------------------------------------------------

    /**
     * Records a servlet instance under [servletName] and returns its registration handle.
     *
     * **This never calls [Servlet.init].** The returned handle accumulates the mappings, init
     * parameters and load-on-startup value the caller sets; the single lifecycle owner reads them
     * back from [recordedServlets] and performs initialization exactly once. The handle is itself a
     * [ServletConfig] bound to this context, so that owner needs no separate config object.
     *
     * @return the registration handle, or `null` when a servlet is already registered under
     *   [servletName] — the specification's contract for a duplicate name, which callers use to
     *   detect a conflicting contribution. A duplicate is not an error here and does not throw.
     * @throws IllegalArgumentException when [servletName] is blank.
     */
    override fun addServlet(servletName: String, servlet: Servlet): ServletRegistration.Dynamic? =
        registerServlet(servletName, servlet, servlet.javaClass.name)

    /**
     * Loads [className] from the module class loader, instantiates it through its declared
     * no-argument constructor and records the instance under [servletName].
     *
     * Nothing in this module uses this arity — Spring registers instances — but a caller that does
     * gets a real registration rather than a lazily-broken one. See [addServlet] for the duplicate
     * and initialization contracts.
     *
     * @throws IllegalArgumentException when [servletName] is blank, when [className] cannot be
     *   loaded, when it does not implement [Servlet], or when instantiation fails. The underlying
     *   [ServletException] from the instantiation attempt is retained as the cause: this member
     *   cannot declare a checked exception, so the failure is reported rather than swallowed.
     */
    override fun addServlet(servletName: String, className: String): ServletRegistration.Dynamic? {
        val servletClass = loadClass(className, Servlet::class.java, ADD_SERVLET)
        return registerServlet(servletName, instantiateForRegistration(servletClass, ADD_SERVLET), className)
    }

    /**
     * Instantiates [servletClass] through its declared no-argument constructor and records the
     * instance under [servletName]. See [addServlet] for the duplicate and initialization contracts.
     *
     * @throws IllegalArgumentException when [servletName] is blank or instantiation fails; the
     *   underlying [ServletException] is retained as the cause.
     */
    override fun addServlet(
        servletName: String,
        servletClass: Class<out Servlet>,
    ): ServletRegistration.Dynamic? =
        registerServlet(
            servletName,
            instantiateForRegistration(servletClass, ADD_SERVLET),
            servletClass.name,
        )

    /**
     * Instantiates [clazz] through its declared no-argument constructor.
     *
     * No injection, no post-processing and no accessibility override: the specification's contract
     * for this member is construction, and anything more would be this class inventing behaviour a
     * caller cannot see.
     *
     * @throws ServletException when the class has no accessible no-argument constructor or its
     *   constructor fails.
     */
    override fun <T : Servlet> createServlet(clazz: Class<T>): T = instantiate(clazz, CREATE_SERVLET)

    /** The registration recorded under [servletName], or `null` when there is none. */
    override fun getServletRegistration(servletName: String?): ServletRegistration? =
        synchronized(registrationMonitor) { servletsByName[servletName] }

    /**
     * Every servlet registration keyed by name, in registration order. Immutable snapshot.
     *
     * Agrees with [recordedServletsByName] by construction — both read the same backing map — with
     * the difference that this member is typed to the servlet API and that one to the recording
     * type, so the lifecycle owner can reach the servlet instance without a cast.
     */
    override fun getServletRegistrations(): Map<String, ServletRegistration> =
        synchronized(registrationMonitor) { LinkedHashMap(servletsByName) }

    private fun registerServlet(
        servletName: String,
        servlet: Servlet?,
        className: String,
    ): ServletRegistration.Dynamic? {
        requireRegistrationName(servletName, ADD_SERVLET)
        return synchronized(registrationMonitor) {
            if (servletsByName.containsKey(servletName)) {
                null
            } else {
                val registration = RecordedServletRegistration(servletName, servlet, className)
                servletsByName[servletName] = registration
                registration
            }
        }
    }

    // -----------------------------------------------------------------------------------
    // Filter registration
    //
    // Not optional, even though no recorded filter is ever invoked: Boot's auto-configurations
    // contribute filter registration beans and each one calls addFilter during context refresh, so
    // a member that threw here would fail the refresh outright. See [recordedFilters] for why not
    // invoking them is correct for this module.
    // -----------------------------------------------------------------------------------

    /**
     * Records a filter instance under [filterName] and returns its registration handle.
     *
     * @return the handle, or `null` when [filterName] is already registered.
     * @throws IllegalArgumentException when [filterName] is blank.
     */
    override fun addFilter(filterName: String, filter: Filter): FilterRegistration.Dynamic? =
        registerFilter(filterName, filter, filter.javaClass.name)

    /**
     * Loads [className], instantiates it and records it under [filterName]. See [addFilter].
     *
     * @throws IllegalArgumentException when [filterName] is blank, when [className] cannot be
     *   loaded, when it does not implement [Filter], or when instantiation fails; the underlying
     *   [ServletException] is retained as the cause.
     */
    override fun addFilter(filterName: String, className: String): FilterRegistration.Dynamic? {
        val filterClass = loadClass(className, Filter::class.java, ADD_FILTER)
        return registerFilter(filterName, instantiateForRegistration(filterClass, ADD_FILTER), className)
    }

    /**
     * Instantiates [filterClass] and records it under [filterName]. See [addFilter].
     *
     * @throws IllegalArgumentException when [filterName] is blank or instantiation fails; the
     *   underlying [ServletException] is retained as the cause.
     */
    override fun addFilter(
        filterName: String,
        filterClass: Class<out Filter>,
    ): FilterRegistration.Dynamic? =
        registerFilter(
            filterName,
            instantiateForRegistration(filterClass, ADD_FILTER),
            filterClass.name,
        )

    /**
     * Instantiates [clazz] through its declared no-argument constructor. See [createServlet] for the
     * deliberate absence of injection and post-processing.
     *
     * @throws ServletException when the class has no accessible no-argument constructor or its
     *   constructor fails.
     */
    override fun <T : Filter> createFilter(clazz: Class<T>): T = instantiate(clazz, CREATE_FILTER)

    /** The filter registration recorded under [filterName], or `null` when there is none. */
    override fun getFilterRegistration(filterName: String?): FilterRegistration? =
        synchronized(registrationMonitor) { filtersByName[filterName] }

    /** Every filter registration keyed by name, in registration order. Immutable snapshot. */
    override fun getFilterRegistrations(): Map<String, FilterRegistration> =
        synchronized(registrationMonitor) { LinkedHashMap(filtersByName) }

    private fun registerFilter(
        filterName: String,
        filter: Filter?,
        className: String,
    ): FilterRegistration.Dynamic? {
        requireRegistrationName(filterName, ADD_FILTER)
        return synchronized(registrationMonitor) {
            if (filtersByName.containsKey(filterName)) {
                null
            } else {
                val registration = RecordedFilterRegistration(filterName, filter, className)
                filtersByName[filterName] = registration
                registration
            }
        }
    }

    // -----------------------------------------------------------------------------------
    // Listeners
    //
    // Recorded, never invoked by this class. A real container would reject a listener type it does
    // not support; this context records every type instead, which is strictly more permissive and
    // therefore strictly safer here — it dispatches no event of its own accord, so an unsupported
    // type can do no harm, whereas rejecting one would fail context refresh over a contribution
    // this module could simply have noted.
    // -----------------------------------------------------------------------------------

    /** Records [t]. Exposed through [recordedListeners]; never invoked from here. */
    override fun <T : EventListener> addListener(t: T) {
        synchronized(registrationMonitor) { registeredListeners.add(t) }
    }

    /**
     * Loads [className], instantiates it and records the instance. See [addListener].
     *
     * @throws IllegalArgumentException when [className] cannot be loaded, when it is not an
     *   [EventListener], or when instantiation fails; the underlying [ServletException] is retained
     *   as the cause.
     */
    override fun addListener(className: String) {
        val listenerClass = loadClass(className, EventListener::class.java, ADD_LISTENER)
        addListener(instantiateForRegistration(listenerClass, ADD_LISTENER))
    }

    /**
     * Instantiates [listenerClass] and records the instance. See [addListener].
     *
     * @throws IllegalArgumentException when instantiation fails; the underlying [ServletException]
     *   is retained as the cause.
     */
    override fun addListener(listenerClass: Class<out EventListener>) {
        addListener(instantiateForRegistration(listenerClass, ADD_LISTENER))
    }

    /**
     * Instantiates [clazz] through its declared no-argument constructor. See [createServlet] for the
     * deliberate absence of injection and post-processing.
     *
     * @throws ServletException when the class has no accessible no-argument constructor or its
     *   constructor fails.
     */
    override fun <T : EventListener> createListener(clazz: Class<T>): T =
        instantiate(clazz, CREATE_LISTENER)

    // -----------------------------------------------------------------------------------
    // Shared reflective and validation helpers
    // -----------------------------------------------------------------------------------

    /**
     * Constructs [type] through its declared no-argument constructor.
     *
     * Only [ReflectiveOperationException] is caught and translated. Anything else — a linkage error,
     * a static-initializer failure — propagates unchanged, because wrapping it would hide the real
     * fault behind a servlet-shaped message.
     */
    private fun <T : Any> instantiate(type: Class<T>, member: String): T =
        try {
            type.getDeclaredConstructor().newInstance()
        } catch (cause: ReflectiveOperationException) {
            throw ServletException(
                "StubServletContext.$member could not instantiate '${type.name}': it needs an " +
                    "accessible no-argument constructor that completes without throwing.",
                cause,
            )
        }

    /**
     * Instantiates [type] for a registration member that cannot declare a checked exception.
     *
     * The [ServletException] [instantiate] produces is retained as the cause of an
     * [IllegalArgumentException], so the failure is reported in full rather than swallowed while
     * still matching the unchecked-only signature of the `addServlet`, `addFilter` and `addListener`
     * members.
     */
    private fun <T : Any> instantiateForRegistration(type: Class<out T>, member: String): T =
        try {
            instantiate(type, member)
        } catch (cause: ServletException) {
            throw IllegalArgumentException(
                "StubServletContext.$member cannot register '${type.name}': instantiation failed.",
                cause,
            )
        }

    /**
     * Loads [className] from the module class loader and narrows it to [expected].
     *
     * @throws IllegalArgumentException when the class cannot be found or does not implement
     *   [expected]. Both are argument faults, and both are reported with the offending name so a
     *   misconfigured registration is diagnosable from the message alone.
     */
    private fun <T : Any> loadClass(
        className: String,
        expected: Class<T>,
        member: String,
    ): Class<out T> {
        val loaded = try {
            moduleClassLoader.loadClass(className)
        } catch (cause: ClassNotFoundException) {
            throw IllegalArgumentException(
                "StubServletContext.$member could not load '$className' from the module class " +
                    "loader.",
                cause,
            )
        }
        require(expected.isAssignableFrom(loaded)) {
            "StubServletContext.$member was given '$className', which does not implement " +
                "'${expected.name}'."
        }
        return loaded.asSubclass(expected)
    }

    /** Rejects a blank registration name, which the specification requires and no caller intends. */
    private fun requireRegistrationName(name: String, member: String) {
        require(name.isNotBlank()) {
            "StubServletContext.$member requires a non-blank registration name."
        }
    }

    // -----------------------------------------------------------------------------------
    // Recording registration handles
    // -----------------------------------------------------------------------------------

    /**
     * The behaviour a servlet registration and a filter registration share: a name, a class name,
     * an init-parameter map and the async-supported flag.
     *
     * Everything recorded here is reported back faithfully and consumed by nobody inside this
     * class. Init-parameter semantics follow the specification exactly, including the two contracts
     * a caller can act on: a single set returns `false` on a name clash instead of overwriting, and
     * a bulk set is atomic — it reports every clashing name and applies nothing when there is one.
     */
    abstract class RecordedRegistration internal constructor(
        private val registeredName: String,
        private val declaredClassName: String,
    ) : Registration.Dynamic {

        private val parameterMonitor = Any()
        private val initParameterMap = LinkedHashMap<String, String>()

        @Volatile
        private var asyncSupportedValue: Boolean = false

        /**
         * Whether the registering code asked for asynchronous support.
         *
         * Recorded, and recording `true` contradicts nothing: what Spring consults for an actual
         * request is the request object's own async-supported flag, which this module's request
         * adapter reports as `false` because dispatch is synchronous on the caller's thread.
         */
        val isAsyncSupported: Boolean
            get() = asyncSupportedValue

        /** The registration name. */
        override fun getName(): String = registeredName

        /** The class name recorded at registration — the instance's class for an instance arity. */
        override fun getClassName(): String = declaredClassName

        /** The init parameter value, or `null` when unset. */
        override fun getInitParameter(name: String): String? =
            synchronized(parameterMonitor) { initParameterMap[name] }

        /** An immutable snapshot of the init parameters, in the order they were set. */
        override fun getInitParameters(): Map<String, String> =
            synchronized(parameterMonitor) { LinkedHashMap(initParameterMap) }

        /**
         * Sets one init parameter.
         *
         * @return `true` when it was set, `false` when a parameter of that name already exists.
         * @throws IllegalArgumentException when [name] or [value] is `null`, which is what the
         *   specification prescribes for this member rather than a null-pointer failure.
         */
        override fun setInitParameter(name: String?, value: String?): Boolean {
            requireNotNull(name) { "$registeredName: an init parameter name must not be null." }
            requireNotNull(value) {
                "$registeredName: the init parameter '$name' must not be given a null value."
            }
            return synchronized(parameterMonitor) {
                if (initParameterMap.containsKey(name)) {
                    false
                } else {
                    initParameterMap[name] = value
                    true
                }
            }
        }

        /**
         * Sets several init parameters atomically.
         *
         * @return the names that clash with parameters already set. When that set is non-empty
         *   **nothing** is applied, which is the specification's all-or-nothing contract and the
         *   only behaviour a caller can safely retry against.
         * @throws IllegalArgumentException when [initParameters] is `null`.
         */
        override fun setInitParameters(initParameters: Map<String, String>?): Set<String> {
            requireNotNull(initParameters) {
                "$registeredName: the init parameter map must not be null."
            }
            return synchronized(parameterMonitor) {
                val clashes = initParameters.keys.filterTo(LinkedHashSet()) {
                    initParameterMap.containsKey(it)
                }
                if (clashes.isEmpty()) {
                    initParameterMap.putAll(initParameters)
                }
                Collections.unmodifiableSet(clashes)
            }
        }

        /** Records the async-supported flag. See [isAsyncSupported]. */
        override fun setAsyncSupported(asyncSupported: Boolean) {
            asyncSupportedValue = asyncSupported
        }

        /**
         * A snapshot enumeration of the init parameter names, for subclasses that also have to
         * satisfy a servlet-API member returning an enumeration rather than a map.
         */
        protected fun initParameterNamesEnumeration(): Enumeration<String> =
            synchronized(parameterMonitor) {
                Collections.enumeration(initParameterMap.keys.toList())
            }
    }

    /**
     * A recorded servlet registration, which doubles as the [ServletConfig] for the servlet it
     * registers.
     *
     * Implementing both interfaces on one object is deliberate rather than clever. The lifecycle
     * owner has to hand the servlet a [ServletConfig] whose `getServletContext()` is this context
     * and whose init parameters are the ones recorded for this registration — which is exactly the
     * state already held here, and the two interfaces overlap only on `getInitParameter`, where
     * both define the same contract. So the owner can simply call `servlet.init(registration)`, and
     * no separate config object has to be invented or kept in step with this one.
     *
     * Nothing in this class calls [Servlet.init]; see the class documentation for why that matters.
     */
    inner class RecordedServletRegistration internal constructor(
        servletName: String,
        /**
         * The registered servlet instance, or `null` for a registration made by class or class name
         * that this context could not instantiate — a state the current members cannot produce,
         * because both of those arities instantiate eagerly and fail loudly instead.
         */
        val servlet: Servlet?,
        className: String,
    ) : RecordedRegistration(servletName, className), ServletRegistration.Dynamic, ServletConfig {

        private val mappingMonitor = Any()
        private val mappedUrlPatterns = LinkedHashSet<String>()

        @Volatile
        private var loadOnStartupValue: Int = UNSET_LOAD_ON_STARTUP

        @Volatile
        private var runAsRoleValue: String? = null

        @Volatile
        private var multipartConfigValue: MultipartConfigElement? = null

        @Volatile
        private var servletSecurityValue: ServletSecurityElement? = null

        /**
         * The load-on-startup value the registering code set, or [UNSET_LOAD_ON_STARTUP] when it set
         * none.
         *
         * Exposed because it is the value a real container would use to decide whether to initialize
         * the servlet eagerly. This module's lifecycle owner initializes the dispatcher servlet
         * unconditionally — Boot's default for it is negative, and a dispatcher servlet that is
         * never initialized has null handler mappings — so this is recorded for inspection rather
         * than acted upon.
         */
        val loadOnStartup: Int
            get() = loadOnStartupValue

        /** The URL patterns recorded through [addMapping], in the order they arrived. Snapshot. */
        val urlMappings: List<String>
            get() = synchronized(mappingMonitor) { mappedUrlPatterns.toList() }

        /** The multipart configuration recorded through [setMultipartConfig], or `null`. */
        val multipartConfig: MultipartConfigElement?
            get() = multipartConfigValue

        /** The security constraint recorded through [setServletSecurity], or `null`. */
        val servletSecurity: ServletSecurityElement?
            get() = servletSecurityValue

        /** The registration name, under the name the servlet configuration contract uses for it. */
        override fun getServletName(): String = getName()

        /** The enclosing context, so an initialized servlet resolves resources from this module. */
        override fun getServletContext(): ServletContext = this@StubServletContext

        /** A snapshot enumeration of this registration's init parameter names. */
        override fun getInitParameterNames(): Enumeration<String> = initParameterNamesEnumeration()

        /**
         * Records URL patterns for this servlet.
         *
         * @return an empty set, always. The return value is "the patterns that could **not** be
         *   set", and this context records mappings without ever routing on them, so no pattern can
         *   conflict with another. A real container would return the patterns already mapped to a
         *   different servlet.
         * @throws IllegalArgumentException when no pattern is supplied, per the specification.
         */
        override fun addMapping(vararg patterns: String): Set<String> {
            require(patterns.isNotEmpty()) {
                "${getName()}: addMapping requires at least one URL pattern."
            }
            synchronized(mappingMonitor) { mappedUrlPatterns.addAll(patterns) }
            return emptySet()
        }

        /** The recorded URL patterns. Same snapshot as [urlMappings]. */
        override fun getMappings(): Collection<String> = urlMappings

        /** The recorded run-as role, or `null` when none was set. */
        override fun getRunAsRole(): String? = runAsRoleValue

        /**
         * Records the run-as role. Never enforced here: authorization for this module is decided by
         * the host boundary facade on the retained side. See [declareRoles].
         */
        override fun setRunAsRole(roleName: String?) {
            runAsRoleValue = roleName
        }

        /** Records the load-on-startup order. See [loadOnStartup]. */
        override fun setLoadOnStartup(startupOrder: Int) {
            loadOnStartupValue = startupOrder
        }

        /**
         * Records the security constraint.
         *
         * @return an empty set, always — the return value is "the URL patterns already covered by a
         *   declarative security constraint", and this context declares none.
         */
        override fun setServletSecurity(constraint: ServletSecurityElement?): Set<String> {
            servletSecurityValue = constraint
            return emptySet()
        }

        /**
         * Records the multipart configuration. Recorded rather than applied: no endpoint in this
         * module accepts a multipart body, and the one request body it does accept is JSON.
         */
        override fun setMultipartConfig(config: MultipartConfigElement?) {
            multipartConfigValue = config
        }
    }

    /**
     * A recorded filter registration.
     *
     * Records the mappings, dispatcher types and match-after flag faithfully and is never invoked:
     * see [recordedFilters] for why this module dispatches with no filter chain, and why recording
     * rather than refusing is what keeps Boot's filter contributions from failing context refresh.
     */
    class RecordedFilterRegistration internal constructor(
        filterName: String,
        /** The registered filter instance. Never invoked by this module. */
        val filter: Filter?,
        className: String,
    ) : RecordedRegistration(filterName, className), FilterRegistration.Dynamic {

        private val mappingMonitor = Any()
        private val mappedUrlPatterns = LinkedHashSet<String>()
        private val mappedServletNames = LinkedHashSet<String>()
        private val recordedDispatcherTypes = LinkedHashSet<DispatcherType>()

        @Volatile
        private var matchAfterValue: Boolean = false

        /** Every dispatcher type supplied to either mapping member. Snapshot. */
        val dispatcherTypes: Set<DispatcherType>
            get() = synchronized(mappingMonitor) { LinkedHashSet(recordedDispatcherTypes) }

        /** Whether the last mapping asked to be matched after the declared ones. */
        val isMatchAfter: Boolean
            get() = matchAfterValue

        /**
         * Records URL-pattern mappings for this filter.
         *
         * @throws IllegalArgumentException when no pattern is supplied, per the specification.
         */
        override fun addMappingForUrlPatterns(
            types: EnumSet<DispatcherType>?,
            matchAfter: Boolean,
            vararg patterns: String,
        ) {
            require(patterns.isNotEmpty()) {
                "${getName()}: addMappingForUrlPatterns requires at least one URL pattern."
            }
            synchronized(mappingMonitor) {
                mappedUrlPatterns.addAll(patterns)
                types?.let { recordedDispatcherTypes.addAll(it) }
            }
            matchAfterValue = matchAfter
        }

        /** The recorded URL patterns. Snapshot. */
        override fun getUrlPatternMappings(): Collection<String> =
            synchronized(mappingMonitor) { mappedUrlPatterns.toList() }

        /**
         * Records servlet-name mappings for this filter.
         *
         * @throws IllegalArgumentException when no servlet name is supplied, per the specification.
         */
        override fun addMappingForServletNames(
            types: EnumSet<DispatcherType>?,
            matchAfter: Boolean,
            vararg names: String,
        ) {
            require(names.isNotEmpty()) {
                "${getName()}: addMappingForServletNames requires at least one servlet name."
            }
            synchronized(mappingMonitor) {
                mappedServletNames.addAll(names)
                types?.let { recordedDispatcherTypes.addAll(it) }
            }
            matchAfterValue = matchAfter
        }

        /** The recorded servlet names. Snapshot. */
        override fun getServletNameMappings(): Collection<String> =
            synchronized(mappingMonitor) { mappedServletNames.toList() }
    }

    /**
     * A minimal, never-null session cookie configuration.
     *
     * This module creates no session and emits no session cookie — identity arrives already
     * resolved on the request thread from the retained stack — so every value here is recorded and
     * read back and nothing acts on it. It exists because a `null` from
     * [StubServletContext.getSessionCookieConfig] is a latent null-pointer failure inside Spring,
     * which is exactly the kind of obscure breakage a partial context produces.
     *
     * The typed accessors and the generic attribute map are kept independent: a real container
     * aliases them onto one another so that a cookie can be rendered from either, and since no
     * cookie is ever rendered here, aliasing them would be behaviour invented for no observer.
     */
    // Seventeen members, every one of them declared by the session cookie configuration interface.
    // The same reasoning as on the enclosing class applies: the count is the interface's, not this
    // class's, and the suppression is scoped to this declaration.
    @Suppress("TooManyFunctions")
    private class StubSessionCookieConfig : SessionCookieConfig {

        private val attributeMonitor = Any()
        private val cookieAttributes = LinkedHashMap<String, String>()

        @Volatile
        private var cookieName: String? = null

        @Volatile
        private var cookieDomain: String? = null

        @Volatile
        private var cookiePath: String? = null

        @Volatile
        private var cookieComment: String? = null

        @Volatile
        private var httpOnlyFlag: Boolean = true

        @Volatile
        private var secureFlag: Boolean = false

        @Volatile
        private var maxAgeSeconds: Int = UNSET_COOKIE_MAX_AGE

        /** The recorded cookie name, or `null` when unset. */
        override fun getName(): String? = cookieName

        /** Records the cookie name. */
        override fun setName(name: String?) {
            cookieName = name
        }

        /** The recorded cookie domain, or `null` when unset. */
        override fun getDomain(): String? = cookieDomain

        /** Records the cookie domain. */
        override fun setDomain(domain: String?) {
            cookieDomain = domain
        }

        /** The recorded cookie path, or `null` when unset. */
        override fun getPath(): String? = cookiePath

        /** Records the cookie path. */
        override fun setPath(path: String?) {
            cookiePath = path
        }

        /**
         * The recorded comment, or `null`.
         *
         * The comment attribute was removed from the cookie specification and this member is
         * deprecated for removal on the interface; it is implemented because the interface still
         * declares it, and it records and reports rather than throwing so that a caller compiled
         * against an older API is not broken by this module.
         */
        @Deprecated(
            "The cookie comment attribute was removed from the specification; recorded only.",
            level = DeprecationLevel.WARNING,
        )
        override fun getComment(): String? = cookieComment

        /** Records the comment. See [getComment]. */
        @Deprecated(
            "The cookie comment attribute was removed from the specification; recorded only.",
            level = DeprecationLevel.WARNING,
        )
        override fun setComment(comment: String?) {
            cookieComment = comment
        }

        /** Whether the cookie would be marked http-only. Defaults to `true`, the safer value. */
        override fun isHttpOnly(): Boolean = httpOnlyFlag

        /** Records the http-only flag. */
        override fun setHttpOnly(httpOnly: Boolean) {
            httpOnlyFlag = httpOnly
        }

        /** Whether the cookie would be marked secure. Defaults to `false`, matching the API default. */
        override fun isSecure(): Boolean = secureFlag

        /** Records the secure flag. */
        override fun setSecure(secure: Boolean) {
            secureFlag = secure
        }

        /** The recorded max age in seconds; [UNSET_COOKIE_MAX_AGE] means "not set". */
        override fun getMaxAge(): Int = maxAgeSeconds

        /** Records the max age in seconds. */
        override fun setMaxAge(maxAge: Int) {
            maxAgeSeconds = maxAge
        }

        /** The recorded value of a generic cookie attribute, or `null` when unset. */
        override fun getAttribute(name: String): String? =
            synchronized(attributeMonitor) { cookieAttributes[name] }

        /**
         * Records a generic cookie attribute.
         *
         * @throws IllegalArgumentException when [name] is `null`, which is what the specification
         *   prescribes for an unusable attribute name.
         */
        override fun setAttribute(name: String?, value: String?) {
            requireNotNull(name) { "A session cookie attribute name must not be null." }
            synchronized(attributeMonitor) {
                if (value == null) {
                    cookieAttributes.remove(name)
                } else {
                    cookieAttributes[name] = value
                }
            }
        }

        /** An immutable snapshot of the recorded generic cookie attributes. */
        override fun getAttributes(): Map<String, String> =
            synchronized(attributeMonitor) { Collections.unmodifiableMap(LinkedHashMap(cookieAttributes)) }

        private companion object {
            /** The API's "max age not set" sentinel. */
            const val UNSET_COOKIE_MAX_AGE: Int = -1
        }
    }

    /**
     * Constants describing what this context reports about itself.
     *
     * Public so that a test, and the lifecycle owner, can assert against the same values this class
     * returns instead of restating them and drifting.
     */
    companion object {

        /** See [getContextPath]: the empty string, deliberately, and never `"/"`. */
        const val CONTEXT_PATH: String = ""

        /** The Jakarta Servlet major version this context implements. */
        const val SERVLET_MAJOR_VERSION: Int = 6

        /** The Jakarta Servlet minor version this context implements. */
        const val SERVLET_MINOR_VERSION: Int = 1

        /** The stable context name reported by [getServletContextName]. */
        const val SERVLET_CONTEXT_NAME: String = "metabase-bookmarks"

        /** The stable server identification reported by [getServerInfo]. */
        const val SERVER_INFO: String =
            "Metabase backend module host (metabase-bookmarks; in-process dispatch, no container)"

        /** The stable logical server name reported by [getVirtualServerName]. */
        const val VIRTUAL_SERVER_NAME: String = "metabase-bookmarks"

        /** The value a registration reports before any load-on-startup order is set. */
        const val UNSET_LOAD_ON_STARTUP: Int = -1

        /** The session timeout this context reports: the specification's "never times out". */
        const val NO_SESSION_TIMEOUT: Int = 0

        /**
         * The character encoding this context reports for both requests and responses.
         *
         * Taken from the JDK's own canonical UTF-8 name rather than written as a literal, so the
         * value cannot drift from the charset the rest of the module encodes with.
         */
        val CHARACTER_ENCODING: String = StandardCharsets.UTF_8.name()

        /** The only session tracking mode this context supports. Immutable. */
        val DEFAULT_SESSION_TRACKING_MODES: Set<SessionTrackingMode> =
            Collections.unmodifiableSet(EnumSet.of(SessionTrackingMode.COOKIE))

        /** Servlet-context resource paths are absolute; class loader resource names are not. */
        private const val RESOURCE_PATH_SEPARATOR: String = "/"

        /** The JVM property naming the temporary directory published under the context attribute. */
        private const val TEMP_DIRECTORY_PROPERTY: String = "java.io.tmpdir"

        private const val ADD_SERVLET: String = "addServlet"
        private const val ADD_FILTER: String = "addFilter"
        private const val ADD_LISTENER: String = "addListener"
        private const val CREATE_SERVLET: String = "createServlet"
        private const val CREATE_FILTER: String = "createFilter"
        private const val CREATE_LISTENER: String = "createListener"

        /**
         * The loader that loaded this class, which at runtime is the module's own child-first
         * loader because this class ships inside the shaded module artifact. Falls back to the
         * system loader for the theoretical case of a bootstrap-loaded definition, so the context
         * is never left without a loader to resolve resources from.
         */
        private val DEFAULT_CLASS_LOADER: ClassLoader =
            StubServletContext::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

        private val LOGGER: Logger = LoggerFactory.getLogger(StubServletContext::class.java)
    }
}
