package metabase.bookmarks.servlet

import jakarta.servlet.Servlet
import jakarta.servlet.ServletConfig
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.web.server.WebServer
import org.springframework.boot.web.server.WebServerException
import org.springframework.boot.web.server.servlet.ServletWebServerFactory
import org.springframework.boot.web.servlet.ServletContextInitializer
import org.springframework.stereotype.Component

/**
 * The [ServletWebServerFactory] that lets this module run a **real Spring Boot application** with
 * **no servlet container and no bound port**.
 *
 * ## Authority
 *
 * AAP §0.4.4 specifies it in these terms: "A `NoOpWebServerFactory` bean implementing
 * `ServletWebServerFactory`, returning a `WebServer` whose `start()` and `stop()` do nothing and
 * whose `getPort()` returns -1. Boot's servlet-web lifecycle is satisfied, the `DispatcherServlet`
 * is registered through the ordinary `ServletRegistrationBean` path against `StubServletContext`,
 * and **no port is bound**." The Tomcat starter is excluded from this module's Gradle
 * configurations, so no real factory can be auto-configured in its place. AAP §0.4.1 names the file
 * and §0.5.1 its transformation row; §0.4.5 and §0.7.5 record that these servlet adapters are the
 * highest-risk new code in the port, having no retained counterpart to diff against, which is why
 * every decision below is written down rather than left to be inferred.
 *
 * ## Why a real Boot application, and therefore why this class has to exist
 *
 * A hand-built annotation-configured web application context with a manually initialized dispatcher
 * servlet would be Spring WebMVC wearing Boot's artifacts: no auto-configuration would run, so
 * `application.properties` would not be bound, the validator and the message converters would have
 * to be hand-registered, and `@RestControllerAdvice` would depend on a hand-wired
 * exception-resolver chain (AAP §0.4.4). Running a real `SpringApplication` is what makes
 * `DispatcherServletAutoConfiguration`, `WebMvcAutoConfiguration`, `JacksonAutoConfiguration` and
 * `ValidationAutoConfiguration` all apply — and a Boot application with the servlet web type
 * insists on a [ServletWebServerFactory] bean. This is that bean, and it is the one that costs no
 * listener.
 *
 * ## "No-op" describes the network, not the lifecycle
 *
 * Read this before changing anything here. The returned [WebServer]:
 *
 *  * opens no socket, binds no port, starts no thread, accepts no connection, and reports
 *    [NO_PORT] from `getPort()` — unconditionally, with exactly one possible return value;
 *  * is nevertheless **the one and only place in this module that calls `Servlet.init`**.
 *
 * Those two facts are not in tension, and the second is not optional:
 *
 *  * [StubServletContext] deliberately records registrations without initializing anything, so
 *    nothing else in the module ever reaches `Servlet.init` the way a container's `addServlet`
 *    plus a non-negative `load-on-startup` would;
 *  * Boot's default `load-on-startup` for the dispatcher servlet is negative, and this module's
 *    `application.properties` is frozen at four keys and must not gain a load-on-startup key, so
 *    the value cannot be raised by configuration either;
 *  * without `init`, the dispatcher servlet never reaches `initServletBean()` ->
 *    `initWebApplicationContext()` -> `onRefresh()` -> `initStrategies()`, so its handler mappings,
 *    handler adapters and handler exception resolvers stay null and the first request fails
 *    obscurely inside `service()`.
 *
 * Exactly one place performs that initialization and this is it. `BookmarksModule.init` afterwards
 * only *verifies* the outcome and fails loudly otherwise; it does not initialize.
 *
 * ## Ordering — when initialization has actually happened
 *
 * Boot drives `WebServer.start()` from its web-server start/stop lifecycle bean during
 * `finishRefresh()`. So by the time `SpringApplication.run()` returns inside the module handler's
 * `init`, every recorded servlet has been initialized and the verification above is meaningful.
 * Nothing has to be scheduled, retried or deferred to make that true, and nothing here does.
 *
 * ## Deliberately absent
 *
 * No executor, thread pool, future, thread, timer or scheduled task; no server socket, port or
 * network input/output; no database connection, transaction or schema probe. Dispatch through this
 * module has to stay synchronous on the caller's thread, because the retained host resolves the
 * acting principal from thread-local per-request bindings that the session middleware establishes
 * on that thread (AAP §0.7.3, §0.2.4) — AAP §0.4.4 records that the container-free bootstrap is
 * what makes this "structurally true rather than merely intended". Introducing any of the above
 * here would undo it. The absence of a database touch matters for a second reason: the module
 * handler's `init` must be total, because the host route table reaches the entry point from an
 * unconditional top-level definition that is evaluated during the release compilation sweep, when
 * no database exists.
 *
 * ## Only [ServletWebServerFactory] is implemented
 *
 * Not `ConfigurableServletWebServerFactory` and none of its super-interfaces. Implementing those
 * would opt into port, SSL, compression and context-path configuration that has no meaning here,
 * and — verified against the 4.1.0 artifact — Boot's `ServletWebServerFactoryCustomizer` is a
 * customizer *of* `ConfigurableServletWebServerFactory`, so as a plain [ServletWebServerFactory]
 * this bean is provably not customized by it.
 *
 * ## Resolved API, verified against the artifacts rather than recalled
 *
 * Spring Boot 4 relocated its web-server infrastructure packages, so the fully-qualified names
 * below were confirmed with `unzip -l` and `javap` on the jars this module actually resolves at
 * the 4.1.0 pin, not from memory:
 *
 *  * `org.springframework.boot.web.server.servlet.ServletWebServerFactory` — in
 *    `spring-boot-web-server`, not in `spring-boot`; extends the marker
 *    `org.springframework.boot.web.server.WebServerFactory`, which declares no members, and
 *    declares exactly one: `WebServer getWebServer(ServletContextInitializer...)`.
 *  * `org.springframework.boot.web.server.WebServer` — in `spring-boot-web-server`. Abstract:
 *    `start()`, `stop()`, `getPort()`. **Default**: `shutDownGracefully(GracefulShutdownCallback)`,
 *    which completes immediately with the graceful-shutdown result "immediate", and `destroy()`,
 *    which delegates to `stop()`. Both defaults are exactly right here — there is nothing to drain,
 *    and [NoOpWebServer.stop] is idempotent — so neither is overridden.
 *  * `org.springframework.boot.web.server.WebServerException` — in `spring-boot-web-server`, and
 *    its only public constructor takes a message **and** a cause, which is why every throw site
 *    below supplies one.
 *  * `org.springframework.boot.web.servlet.ServletContextInitializer` — in `spring-boot`, not in
 *    `spring-boot-web-server`; `onStartup(ServletContext)`, declaring the servlet API's checked
 *    exception.
 *
 * ## Bean registration
 *
 * Discovered by the component scan rooted at this module's Boot application class, which covers
 * `metabase.bookmarks` and all its sub-packages. Deliberately unconditional: Boot's own factories
 * are conditional on no user-supplied [ServletWebServerFactory] bean being present, so an
 * unconditional bean here guarantees none of them applies — including the Jetty one, whose
 * condition should not match this host anyway but need not be reasoned about at all once this bean
 * exists. That is worth an assertion rather than an argument, and the module's tests assert that
 * exactly one [ServletWebServerFactory] bean exists in the refreshed context and that its web
 * server reports [NO_PORT].
 *
 * The Kotlin all-open compiler plugin is applied to this module, so no manual `open` modifier is
 * needed for Spring-annotated classes.
 *
 * ## Threading
 *
 * [getWebServer] runs once, on the thread that bootstraps the module context. The returned web
 * server's lifecycle members are idempotent and serialized on a private monitor, so a duplicate
 * `start()` or `stop()` — Boot's default `destroy()` delegating to `stop()` after an explicit
 * `stop()` is the ordinary case — is a no-op rather than a second initialization. Serializing on a
 * monitor introduces no thread: the work always runs on the caller's.
 */
@Component
class NoOpWebServerFactory : ServletWebServerFactory {

    /**
     * The context created by the most recent [getWebServer] call, or `null` before the first.
     *
     * Volatile because it is written on the bootstrap thread and read by tests and diagnostics that
     * may be on another.
     */
    @Volatile
    private var currentServletContext: StubServletContext? = null

    /**
     * The [StubServletContext] the most recent [getWebServer] call registered against, or `null`
     * before the first call.
     *
     * Read-only on purpose, and the context's own inventory members hand out immutable snapshots,
     * so no mutable registration collection is exposed through this accessor. Present so a test or
     * a diagnostic can reach the recorded registrations — the servlet name, the init parameters,
     * the URL mappings and the load-on-startup value the bootstrap actually produced — without this
     * class having to re-report them.
     *
     * It is published as soon as the context is constructed, *before* the initializers run, so that
     * a failed bootstrap leaves the partially registered context available for inspection rather
     * than leaving a previous, misleading one in place.
     */
    val servletContext: StubServletContext?
        get() = currentServletContext

    /**
     * Builds the module's web server: one [StubServletContext], every supplied initializer run
     * against it in the order given, and a fresh [WebServer] that has bound nothing.
     *
     * Boot passes its own self-initializer here, and through it every [ServletContextInitializer]
     * bean in the context: the dispatcher servlet's registration bean registers the servlet, and
     * each filter registration bean registers its filter. Nothing is filtered or reordered — an
     * initializer this class declined to run would be a registration silently lost.
     *
     * A failure from any initializer is wrapped in [WebServerException] naming this factory and the
     * offending initializer, so Boot reports it as a start-up failure with the original cause
     * attached rather than as an opaque one. An [Error] is deliberately exempt and is rethrown
     * untouched: a virtual-machine error is not a registration failure and must keep its own
     * propagation semantics.
     *
     * A fresh web server is constructed on every call and none is cached across calls, so two
     * bootstraps can never share one lifecycle or one recorded inventory.
     *
     * @param initializers the context initializers to run, in the order supplied.
     * @return a web server that has opened nothing and reports [NO_PORT].
     * @throws WebServerException if any initializer fails.
     */
    override fun getWebServer(vararg initializers: ServletContextInitializer): WebServer {
        val context = StubServletContext()
        currentServletContext = context

        initializers.forEachIndexed { position, initializer ->
            runInitializer(context, initializer, position)
        }

        LOGGER.debug(
            "Module servlet context prepared: {} initializer(s) run, {} servlet(s) and {} filter(s) " +
                "recorded, no port bound.",
            initializers.size,
            context.recordedServlets.size,
            context.recordedFilters.size,
        )
        return NoOpWebServer(context)
    }

    /**
     * Runs one initializer, converting a failure into a start-up failure that names it.
     *
     * `onStartup` declares the servlet API's checked exception and a registration bean reports a
     * broken bean with an unchecked one, so both have to be converted; [asStartupFailure] is the one
     * place that policy — and the deliberate exemption of [Error] from it — is expressed.
     */
    private fun runInitializer(
        context: StubServletContext,
        initializer: ServletContextInitializer,
        position: Int,
    ) {
        asStartupFailure({ initializerFailureMessage(initializer, position) }) {
            initializer.onStartup(context)
        }
    }

    /** The start-up failure text for an initializer, naming this factory and which initializer failed. */
    private fun initializerFailureMessage(initializer: ServletContextInitializer, position: Int): String =
        "NoOpWebServerFactory: context initializer #$position (${initializer.javaClass.name}) failed " +
            "while registering against the module servlet context. The module context cannot start; " +
            "no port was bound and nothing was initialized."

    /**
     * The web server that binds nothing and initializes everything.
     *
     * Private because it is an implementation detail of [NoOpWebServerFactory]: callers hold it as a
     * [WebServer], which is the whole of the contract Boot uses.
     */
    private class NoOpWebServer(private val context: StubServletContext) : WebServer {

        /** Serializes [start] and [stop] so a duplicate call cannot interleave with a live one. */
        private val lifecycleMonitor = Any()

        /**
         * The servlets this server initialized, in initialization order.
         *
         * Guarded by [lifecycleMonitor]; [stop] walks it in reverse so teardown mirrors start-up.
         */
        private val initializedServlets = ArrayList<ServletEntry>()

        /**
         * Whether [start] has run. Volatile so the state is visible to a reader that did not acquire
         * [lifecycleMonitor], which is what makes the idempotency guard honest rather than
         * best-effort.
         */
        @Volatile
        private var started: Boolean = false

        /**
         * Always [NO_PORT], with exactly one possible return value.
         *
         * Nothing is listening, and reporting a plausible-looking port number would be a lie that
         * some diagnostic would eventually believe.
         */
        override fun getPort(): Int = NO_PORT

        /**
         * Completes the servlet lifecycle: fires `contextInitialized`, then initializes every
         * recorded servlet. Opens no socket, starts no thread and schedules nothing.
         *
         * Idempotent — a second call returns immediately. The started state is entered *before* the
         * work begins, deliberately: if initialization fails part-way, Boot aborts the refresh and
         * closes the context, and the resulting [stop] must still be able to destroy the servlets
         * that did initialize.
         *
         * `contextInitialized` is fired first, which is the order a real container uses. In practice
         * this module's auto-configuration set registers no servlet context listener, so that step
         * is defence against a silent gap rather than an active path — a future dependency that does
         * register one is honoured instead of being dropped without a trace.
         *
         * @throws WebServerException if a listener or a servlet fails to initialize.
         */
        override fun start() {
            synchronized(lifecycleMonitor) {
                if (started) {
                    return
                }
                started = true
                context.fireContextInitialized()
                initializeRecordedServlets()
                LOGGER.debug(
                    "Module web server started: {} servlet(s) initialized, no port bound.",
                    initializedServlets.size,
                )
            }
        }

        /**
         * Reverses [start]: destroys every servlet this server initialized, in reverse
         * initialization order, then fires `contextDestroyed` in reverse registration order.
         *
         * Idempotent — a second call returns immediately, which is what makes Boot's default
         * `destroy()` (it delegates to this member) safe after an explicit stop. A failure from one
         * `destroy` is logged and the remaining servlets are still destroyed, so one broken teardown
         * cannot skip the rest; nothing is swallowed silently. The started flag is cleared in a
         * `finally`, so a failure while firing `contextDestroyed` cannot leave this server claiming
         * to be running.
         */
        override fun stop() {
            synchronized(lifecycleMonitor) {
                if (!started) {
                    return
                }
                try {
                    destroyInitializedServlets()
                    context.fireContextDestroyed()
                } finally {
                    started = false
                }
            }
        }

        /**
         * Initializes every recorded servlet, in ascending load-on-startup order and, within equal
         * values, in registration order.
         *
         * Every recorded servlet is initialized regardless of its load-on-startup value, the
         * negative default included. A container would defer a negative value until first use, but
         * nothing here would ever perform the deferred call, and an uninitialized dispatcher servlet
         * is precisely the failure this class exists to prevent.
         *
         * The registration-order tie-break is not incidental: the sort is by load-on-startup only
         * and the standard library's `sortedBy` is stable, so entries that share a value keep the
         * relative order the context recorded them in.
         */
        private fun initializeRecordedServlets() {
            context.recordedServlets
                .mapNotNull { registration ->
                    registration.servlet?.let { servlet -> ServletEntry(registration, servlet) }
                }
                .sortedBy { entry -> entry.registration.loadOnStartup }
                .forEach { entry -> initialize(entry) }
        }

        /**
         * Initializes one servlet and records it for teardown.
         *
         * The configuration handed to the servlet is the registration itself. That is the recording
         * context's own documented contract for this call — the registration implements
         * [ServletConfig], reporting the registered servlet name, that registration's init
         * parameters and the enclosing [StubServletContext] — so no parallel configuration object
         * is invented, and none can drift out of step with the registration it describes.
         *
         * A failure is fatal to start-up by design: a dispatcher servlet whose `init` failed must
         * never survive to serve a request with null handler mappings. The conversion is
         * [asStartupFailure], exactly as for an initializer, so both stages report failures the same
         * way and both exempt [Error] the same way. The entry is recorded for teardown only after a
         * successful `init`, so [stop] never destroys a servlet that never initialized.
         */
        private fun initialize(entry: ServletEntry) {
            val config: ServletConfig = entry.registration
            asStartupFailure({ initFailureMessage(entry) }) { entry.servlet.init(config) }
            initializedServlets += entry
        }

        /** The start-up failure text for a servlet, naming this factory and which servlet failed. */
        private fun initFailureMessage(entry: ServletEntry): String =
            "NoOpWebServerFactory: servlet '${entry.name}' (${entry.servlet.javaClass.name}) failed to " +
                "initialize. The module context cannot start; a servlet that did not initialize would " +
                "answer requests with no handler mappings."

        /**
         * Destroys the initialized servlets in reverse initialization order, logging and continuing
         * on failure so that one broken `destroy` cannot skip the others.
         *
         * The list is drained first, so a teardown that partially fails cannot destroy the same
         * servlet twice on a later call. An [Error] is exempt here for the same reason it is exempt
         * from [asStartupFailure]: it is rethrown rather than logged and continued past.
         */
        private fun destroyInitializedServlets() {
            val pending = initializedServlets.reversed()
            initializedServlets.clear()
            pending.forEachIndexed { position, entry ->
                runCatching { entry.servlet.destroy() }.onFailure { failure ->
                    if (failure is Error) {
                        throw failure
                    }
                    LOGGER.warn(
                        "Module web server: servlet '{}' failed to destroy; continuing with the remaining " +
                            "{} servlet(s).",
                        entry.name,
                        pending.size - position - 1,
                        failure,
                    )
                }
            }
        }

        /**
         * One recorded servlet paired with the non-null instance to initialize.
         *
         * The pair exists so the null check on the recorded instance happens once, when the
         * initialization order is computed, rather than being repeated at every use.
         */
        private class ServletEntry(
            val registration: StubServletContext.RecordedServletRegistration,
            val servlet: Servlet,
        ) {
            /** The registered servlet name, as the configuration contract reports it. */
            val name: String get() = registration.getServletName()
        }
    }

    /**
     * The one value this factory reports about itself — public so a test asserts against it instead
     * of restating it — plus the logger and the single failure-conversion policy both start-up stages
     * share.
     */
    companion object {

        /**
         * The port [WebServer.getPort] reports: -1, the value Boot's own contract uses for "this web
         * server is not listening". Nothing here binds a port, so this is the only value the member
         * can return.
         */
        const val NO_PORT: Int = -1

        private val LOGGER: Logger = LoggerFactory.getLogger(NoOpWebServerFactory::class.java)

        /**
         * Runs [action], converting a failure into a [WebServerException] carrying [message] and the
         * original cause, so Boot reports it as a start-up failure rather than as an opaque one.
         *
         * Every stage of the module's start-up that can fail — running a context initializer, and
         * initializing a servlet — goes through this one member, which is why the policy it encodes
         * is stated once rather than restated per call site:
         *
         *  * a checked servlet-API failure and an unchecked failure are both converted, because both
         *    are ways the same registration or initialization step reports that it did not work;
         *  * an [Error] is rethrown untouched. A virtual-machine error is not a start-up failure of
         *    this module's making, and wrapping one in a [RuntimeException] would let an upstream
         *    handler treat it as ordinary. It reaches Boot's own failure handling either way, and it
         *    keeps its own propagation semantics on the way.
         *
         * [message] is a lambda so the string is composed only on the failing path.
         */
        private inline fun <T> asStartupFailure(message: () -> String, action: () -> T): T =
            runCatching(action).getOrElse { failure ->
                if (failure is Error) {
                    throw failure
                }
                throw WebServerException(message(), failure)
            }
    }
}
