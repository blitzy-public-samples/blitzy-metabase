/*
 * BookmarksApplication.kt -- the container-free Spring Boot bootstrap for the ported bookmarks module.
 *
 * This file has NO retained counterpart. Every other source file in `backend/bookmarks` was derived from
 * something: a `defendpoint`, a Toucan call, a HoneySQL builder, a Malli schema. This one is synthesized
 * whole from the runtime-topology decision in AAP 0.4.4, so there is nothing to diff it against and the
 * comments below are the only record of why each line is the way it is. They are written for the reader
 * who arrives with a plausible simplification in mind; each of the paragraphs marked "why not" answers one.
 *
 * Seam position (AAP 0.2.4). This file sits INSIDE the child-first classloader, on the module side of the
 * seam. The only type it may name from the host adapter is one of the eight SPI types, and below it names
 * exactly one of them -- `HostServices`. It names no Clojure type at all, and no Clojure type could be
 * compiled here in any case: `org.clojure:clojure` is absent from this module's Gradle configurations. The
 * gate is not that absence, though, nor the import list: it is `:bookmarks:verifySeamBytecode`, which reads
 * the constant pool of every class file this module compiles, plus `:bookmarks:verifySeamStringLiterals`,
 * which scans source for a forbidden name reached reflectively. `compileOnly(project(":clojure-compat"))`
 * puts every compat class on this module's compile classpath, so the compiler would accept a reference to
 * the entry point, the class loader, the scope guard or the facade implementation; all of those are
 * forbidden and the bytecode check is what says so.
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that, and its
 * absence is not licence to lower the bar. What binds instead is the AAP: 0.9.2's MUST-NOT list and Interop
 * Boundary clause, 0.2.4's one-seam / no-schema-authority / synchronous-dispatch rules, and the gates of
 * 0.10.
 */

package metabase.bookmarks

import metabase.bookmarks.servlet.NoOpWebServerFactory
import metabase.compat.HostServices
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.web.servlet.DispatcherServlet

/**
 * The Spring Boot application class for the `/api/bookmark` module, and the factory that starts it.
 *
 * ## What this is, and what it deliberately is not
 *
 * AAP 0.4.4 requires a **real** Boot application here, and rules out the obvious lighter alternative in
 * terms: a hand-built `AnnotationConfigWebApplicationContext` with a manually initialized
 * `DispatcherServlet` would be "Spring Framework WebMVC wearing Boot's artifacts". No auto-configuration
 * would run, so `application.properties` would not be bound, the `jakarta.validation` validator and the
 * message converters would have to be hand-registered, and `@RestControllerAdvice` would depend on a
 * hand-wired exception-resolver chain. Each of those is a component the REST-parity gate measures directly,
 * and each would then be parity-by-hand rather than parity-by-construction. So: `SpringApplication`,
 * `WebApplicationType.SERVLET`, and the full auto-configuration set.
 *
 * What makes that affordable without a servlet container is the pair of siblings in
 * [metabase.bookmarks.servlet]: [NoOpWebServerFactory] satisfies Boot's servlet-web lifecycle with a
 * `WebServer` that starts nothing and reports port [NoOpWebServerFactory.NO_PORT], and
 * `StubServletContext` is the `ServletContext` that Boot's ordinary `ServletRegistrationBean` path
 * registers the `DispatcherServlet` against. `spring-boot-starter-tomcat` is excluded from this module, so
 * no real factory can be auto-configured in its place and nothing binds a listener in Metabase's JVM.
 *
 * ## Component scan
 *
 * `@SpringBootApplication` roots the scan at this class's package, `metabase.bookmarks`, which is what
 * brings in `.config`, `.servlet`, `.web`, `.web.dto`, `.service` and `.db` without naming any of them.
 * That indirection is not stylistic: the configuration and web classes are written by separate passes, and
 * a compile-time reference to one of them from here would make this file's compilation depend on the order
 * in which they land. Scanning by package also means a later module class needs no edit here.
 *
 * `proxyBeanMethods = false` because this class declares no `@Bean` method, so there is nothing for CGLIB
 * to intercept; AAP 0.4.4 asks for that form wherever proxying is unnecessary. (The Kotlin `spring`
 * compiler plugin still opens the class, which is what makes the annotation safe to add rather than a
 * latent `final`-class failure.)
 *
 * ## Two callers, both first-class
 *
 *  1. `BookmarksModule.init(HostServices)` in production: it calls [start], keeps the returned context, and
 *     takes the `DispatcherServlet` out of it for dispatch.
 *  2. The module's own unit tests, which must run **with no database at all**. Nothing in [start] touches a
 *     connection (see "Totality" below), and the `configure` hook exists precisely so a test can adjust the
 *     application -- profiles, default properties, extra initializers -- without this file knowing that
 *     tests exist. The build enforces the no-database part rather than trusting it: the version catalog
 *     declares no JDBC driver, no connection pool and no mocking library, and
 *     `RepositoriesMode.FAIL_ON_PROJECT_REPOS` stops any module adding one.
 *
 * ## Totality -- the constraint that is invisible until a release build breaks (AAP 0.6.3)
 *
 * Starting this context must not require a database, a schema or a network. The reason is upstream of this
 * module: the `"/bookmark"` value in the retained router's private `route-map` is reached from an
 * unconditional top-level `def` that is evaluated during the release AOT sweep -- when no application
 * database exists, when the uberjar-embedded module jar has not been built yet, and even on the
 * `-Dmb.bookmarks.impl=clojure` rollback arm where this class is never used for a request. So [start] opens
 * no JDBC connection, runs no Exposed transaction and probes no schema. It stores the [HostServices]
 * reference and reads neither of its two members. `Database.connect` is lazy by design and belongs to
 * `config/ExposedConfig.kt`; nothing here may force a connection, and nothing here calls a facade method,
 * because identity and permissions are per-request concerns bound to the request thread.
 *
 * ## Synchronous dispatch (AAP 0.7.3)
 *
 * There is no executor, task executor, async servlet support, `CompletableFuture`, thread pool or scheduler
 * anywhere in this bootstrap, and none may be added. The permission machinery on the retained side resolves
 * the acting principal from thread-local dynamic vars bound per request by the session middleware; a thread
 * hop does not lose the request, it loses the *principal*, and the symptom is a wrong permission answer
 * rather than an exception. That failure mode is why this is stated as a prohibition on the bootstrap and
 * not as a note about dispatch.
 *
 * @see start for the factory and the order its steps must occur in.
 */
@SpringBootApplication(proxyBeanMethods = false)
// Detekt reads a class whose only members live in a companion object as a utility class and asks for a
// private constructor. That advice is wrong here and would break the module: Spring instantiates the
// annotated class as the context's primary configuration bean, so the no-argument constructor has to stay
// reachable. Detekt is advisory in this build (every Detekt task runs with `ignoreFailures = true`), and
// the suppression is here so the judgement is recorded rather than rediscovered.
@Suppress("UtilityClassWithPublicConstructor")
class BookmarksApplication {

    companion object {

        /**
         * Bean name under which [start] registers the host-supplied [HostServices] before refresh.
         *
         * `config/HostConfig.kt` takes the instance by type through constructor injection and republishes
         * its two members as beans, so this name is not on the hot path of any lookup. It is a `const`
         * rather than a literal in two files so that a by-name lookup -- in a test asserting the singleton
         * is present, say -- cannot drift from the registration.
         */
        const val HOST_SERVICES_BEAN_NAME: String = "hostServices"

        private val LOGGER: Logger = LoggerFactory.getLogger(BookmarksApplication::class.java)

        /**
         * Builds, starts and verifies the module's Spring Boot context.
         *
         * Callable exactly once per module instance in production; `BookmarksModule` owns the lifecycle and
         * this class deliberately keeps no reference to what it returns. There is no static field holding
         * the context, no cache and no idempotence check here, because a second live context would be a
         * caller bug that hiding behind a memoized field would turn into a silent one.
         *
         * ### The order below is load-bearing
         *
         * `SpringApplication`'s constructor is not inert. It calls `getSpringFactoriesInstances` three
         * times -- for the bootstrap-registry initializers, the context initializers and the application
         * listeners -- and each of those reads `META-INF/spring.factories` through the class loader derived
         * from the application's `ResourceLoader`. It also calls `WebApplicationType.deduce()`, which
         * probes for servlet classes through the thread context class loader. Two consequences follow, and
         * both are easy to get wrong in a way that only fails in production:
         *
         *  * the [DefaultResourceLoader] must be handed to the **constructor**, not installed afterwards
         *    with `setResourceLoader`, or the factories lookup has already run against the wrong loader --
         *    and in production that is the parent loader, which carries no Spring at all;
         *  * the thread context class loader must already be the module loader **before** construction, not
         *    merely around `run()`.
         *
         * `setInitializers` is called by that same constructor and *replaces* the initializer list, so
         * [hostContextInitializer] is added after construction rather than before.
         *
         * @param host the two host-supplied values -- the boundary facade and the application-database
         *   `DataSource` -- registered as a singleton before refresh and otherwise untouched. Neither
         *   member is read here.
         * @param moduleLoader the child-first module class loader. Defaults to [defaultModuleLoader], which
         *   takes it from this class's own loader: this class is loaded *by* the module loader, so its
         *   loader *is* the module loader. Deliberately never `Thread.currentThread().contextClassLoader` --
         *   a request thread arrives carrying the **parent**, and reading it here would silently produce a
         *   context that cannot see its own resources.
         * @param configure a hook applied to the fully configured [SpringApplication] immediately before
         *   `run()`, so a caller can add profiles, default properties or initializers. Invoked last, so a
         *   caller can also override any decision this method made; that is the point of it.
         * @return the refreshed, verified context, with the thread context class loader already restored.
         * @throws IllegalStateException if the refreshed context does not satisfy the two startup
         *   invariants of [verifyStartupInvariants]. The context is closed before the exception is thrown,
         *   since the caller never receives a handle with which to close it.
         */
        fun start(
            host: HostServices,
            moduleLoader: ClassLoader = defaultModuleLoader(),
            configure: (SpringApplication) -> Unit = {},
        ): ConfigurableApplicationContext {
            val currentThread = Thread.currentThread()
            val previousLoader = currentThread.contextClassLoader
            currentThread.contextClassLoader = moduleLoader
            try {
                val application = buildApplication(host, moduleLoader)
                configure(application)
                val context = application.run()
                verifyStartupInvariants(context, moduleLoader)
                return context
            } finally {
                // Restored on every path -- normal return, a failed refresh, and a failed invariant check
                // alike. The install above is a mutation of a thread this module borrows and does not own:
                // in production it is Metabase's Jetty request thread, which goes on to serve other
                // prefixes, and leaving the child loader on it would change class resolution for retained
                // Clojure code that has nothing to do with bookmarks (AAP 0.4.4).
                currentThread.contextClassLoader = previousLoader
            }
        }

        /**
         * The module class loader, taken from this class's own loader.
         *
         * A class is loaded by exactly one loader, and in production this class is loaded by the child-first
         * module loader over the shaded jar; so its loader is that loader, with no lookup, no service call
         * and no reference to the host adapter's internals -- which the seam forbids naming from here in any
         * case. Under a Gradle unit-test run the same expression yields the ordinary test loader, which is
         * the correct answer there for the same reason.
         *
         * The fallback covers only the theoretical case of a class defined by the bootstrap loader, where
         * `getClassLoader()` is specified to return `null`.
         */
        fun defaultModuleLoader(): ClassLoader =
            BookmarksApplication::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

        private fun buildApplication(host: HostServices, moduleLoader: ClassLoader): SpringApplication {
            // The resource loader goes in through the constructor. See the ordering note on `start`.
            // It is also what makes `classpath:/application.properties` resolvable: that file ships inside
            // the shaded module jar, which is deliberately NOT on the tools.deps parent classpath, so a
            // context whose resource loader delegated to the parent would find no properties at all and
            // would silently run on Boot's defaults.
            val application = SpringApplication(
                DefaultResourceLoader(moduleLoader),
                BookmarksApplication::class.java,
            )

            // Stated programmatically as well as in `application.properties`, as AAP 0.4.4 requires. The two
            // agree, so neither overrides the other; the property is what a reader inspecting the artifact
            // sees, and this call is what holds if the property file is ever missed. The setting is not
            // cosmetic: without the servlet web type there is no `DispatcherServlet`, no handler mapping
            // resolves, and every /api/bookmark endpoint answers 404.
            application.setWebApplicationType(WebApplicationType.SERVLET)

            // Likewise belt-and-braces. A Spring banner in Metabase's Log4j 2 output is noise attributable
            // to nothing.
            application.setBannerMode(Banner.Mode.OFF)

            // The host owns this context's lifecycle, so Boot must not register a JVM-global shutdown hook
            // for it. Two reasons, both concrete: Metabase manages its own shutdown ordering and a hook
            // added by a module would close this context at a point the host did not choose; and the hook
            // holds a strong reference to the context and therefore to the child class loader, which would
            // pin the whole shaded graph in memory after a rollback to the retained implementation.
            application.setRegisterShutdownHook(false)

            // `deduceMainApplicationClass()` walks the call stack for a `main` method to decide which
            // logger Boot's start-up lines are attributed to. In production there is no `main` on the stack
            // -- the caller is a Ring handler -- and under a test runner it would find the runner's own
            // launcher class. Naming it here makes that attribution deterministic and honest in the host's
            // log, which is the whole value of leaving `logStartupInfo` at its default.
            application.setMainApplicationClass(BookmarksApplication::class.java)

            application.addInitializers(hostContextInitializer(host, moduleLoader))
            return application
        }

        /**
         * The one initializer this file installs: class-loader correctness, then the host singleton.
         *
         * Runs after the context object exists and before `refresh()`, which is the only window in which
         * both halves of its job are still possible.
         *
         * `loadClass` delegation alone is not sufficient for the first half (AAP 0.4.4). Spring's resource
         * loading and the Jakarta Validation provider lookup both consult a class loader that is not the
         * one that loaded the calling class -- the context's own loader for resources, the bean class
         * loader for auto-configuration imports and bean-definition resolution. The host adapter does
         * install the module loader as thread context class loader around `init` and around every dispatch,
         * and [start] does the same, but a context that *depends* on who happens to be calling is a context
         * that works in the test that boots it and fails on the first request thread. So both loaders are
         * set explicitly here.
         */
        private fun hostContextInitializer(
            host: HostServices,
            moduleLoader: ClassLoader,
        ): ApplicationContextInitializer<ConfigurableApplicationContext> =
            ApplicationContextInitializer { context ->
                // The explicit setter calls are deliberate: `getClassLoader()` is inherited from
                // `ResourceLoader` while `setClassLoader` is declared on `ConfigurableApplicationContext`,
                // so Kotlin does not pair them into an assignable synthetic property. The same holds for
                // `setWebApplicationType` above.
                context.setClassLoader(moduleLoader)
                val beanFactory = context.beanFactory
                beanFactory.setBeanClassLoader(moduleLoader)

                // Registered as a pre-built singleton rather than declared as a `@Bean`, because the value
                // arrives from outside the context: it is handed in at `ModuleHandler.init`, and a `@Bean`
                // method would have nowhere to get it from without a mutable static, which this file
                // deliberately does not have. A manually registered singleton participates in autowiring
                // by type, so `config/HostConfig.kt` takes it by constructor injection and republishes its
                // facade and DataSource members as beans -- which is what lets the parity tests substitute
                // a recording facade for the real one (AAP 0.4.5).
                beanFactory.registerSingleton(HOST_SERVICES_BEAN_NAME, host)
            }

        /**
         * Asserts the two properties of a refreshed context that would otherwise fail obscurely, later.
         *
         * Both are checked, and both failures are reported together, because a diagnostic that stops at the
         * first problem sends the reader back for a second run to learn the second.
         *
         * **No port is bound.** Nothing in this module may open a listener in Metabase's JVM (AAP 0.4.4,
         * 0.9.4). The check is equality against [NoOpWebServerFactory.NO_PORT] rather than a range test,
         * because that constant is the no-op server's own answer and any other value means a different
         * `ServletWebServerFactory` was auto-configured in its place -- which in turn would mean a servlet
         * container artifact had returned to this module's classpath. Note that an ephemeral bound port
         * reports as `0`, so a range test written as "is it positive" would pass exactly the case that
         * matters most.
         *
         * **The `DispatcherServlet` is initialized.** In a real container, `addServlet(...)` plus a
         * non-negative `load-on-startup` is what triggers `Servlet.init(ServletConfig)`; a stub context does
         * not do it, and Boot's default `spring.mvc.servlet.load-on-startup` is `-1`. The initialization is
         * therefore performed in exactly one place -- the `WebServer` that [NoOpWebServerFactory] returns
         * initializes every servlet the stub context recorded when Boot starts it during `finishRefresh()`
         * -- and this method is where that outcome is *checked*. An uninitialized `DispatcherServlet` has no
         * handler mappings, no message converters and no exception resolvers, so it does not fail at
         * startup: it answers the first real request with a 404 or a 500 and sends the reader looking at the
         * controller. That is the single most likely obscure failure in this design, which is why it is
         * verified here rather than assumed.
         *
         * The class loader that [start] installed is included in the success line so that a support log
         * records which loader the context was built against; a mismatch there is the signature of the
         * whole class of thread-context-class-loader faults.
         */
        private fun verifyStartupInvariants(
            context: ConfigurableApplicationContext,
            moduleLoader: ClassLoader,
        ) {
            val failures = mutableListOf<String>()
            val boundPort = verifyNoPortBound(context, failures)
            val dispatcherServletName = verifyDispatcherServletInitialized(context, failures)

            if (failures.isEmpty()) {
                LOGGER.info(
                    "Bookmarks module context started: servlet '{}' initialized, web server port {}, " +
                        "class loader {}.",
                    dispatcherServletName,
                    boundPort,
                    moduleLoader,
                )
                return
            }

            // The caller never receives a handle to a context that failed verification, so this method is
            // the only place that can close it. Closing is attempted before the throw and its own failure is
            // logged rather than propagated, so a secondary fault cannot mask the primary diagnostic.
            runCatching { context.close() }.onFailure { closeFailure ->
                LOGGER.warn(
                    "Bookmarks module context failed verification and could not be closed cleanly; " +
                        "the original failures follow.",
                    closeFailure,
                )
            }
            throw IllegalStateException(
                failures.joinToString(
                    separator = "\n  - ",
                    prefix = "The bookmarks module Spring context refreshed but is not usable " +
                        "(${failures.size} failed invariant(s)):\n  - ",
                    postfix = "\nThe context has been closed. This is a wiring fault in " +
                        "backend/bookmarks, not a request-time error.",
                ),
            )
        }

        /**
         * @return the port the module's web server reports, or `null` when there is no web server to ask.
         */
        private fun verifyNoPortBound(
            context: ConfigurableApplicationContext,
            failures: MutableList<String>,
        ): Int? {
            val webServerContext = context as? WebServerApplicationContext
            val webServer = webServerContext?.webServer
            when {
                webServerContext == null ->
                    failures += "the refreshed context is a ${context.javaClass.name}, which is not a " +
                        "servlet web-server application context; the servlet web application type did " +
                        "not take effect, so no DispatcherServlet and no handler mapping exist"

                webServer == null ->
                    failures += "the servlet web-server application context has no WebServer; Boot's " +
                        "servlet-web lifecycle did not complete, so no servlet was initialized"

                webServer.port != NoOpWebServerFactory.NO_PORT ->
                    failures += "the module's web server reports port ${webServer.port}, but a module " +
                        "inside the host JVM must bind no listener at all (expected " +
                        "${NoOpWebServerFactory.NO_PORT} from " +
                        "${NoOpWebServerFactory::class.java.simpleName}); a real servlet container was " +
                        "auto-configured in its place"
            }
            return webServer?.port
        }

        /**
         * @return the bean name of the sole `DispatcherServlet`, or `null` when there is not exactly one.
         */
        private fun verifyDispatcherServletInitialized(
            context: ConfigurableApplicationContext,
            failures: MutableList<String>,
        ): String? {
            val servletType = DispatcherServlet::class.java
            val dispatcherServlets = context.getBeansOfType(servletType)
            // `singleOrNull` is the whole "exactly one" test: it is null both when the map is empty and
            // when it holds more than one, and the two cases are distinguished below because they have
            // different causes and different fixes.
            val sole = dispatcherServlets.entries.singleOrNull()
            when {
                dispatcherServlets.isEmpty() ->
                    failures += "no ${servletType.simpleName} bean is defined; Boot's dispatcher-servlet " +
                        "auto-configuration did not apply, so nothing can route a request"

                sole == null ->
                    failures += "${dispatcherServlets.size} ${servletType.simpleName} beans are defined " +
                        "(${dispatcherServlets.keys.sorted().joinToString()}); exactly one must be, or " +
                        "which one serves a request is undefined"

                sole.value.servletConfig == null ->
                    failures += "the ${servletType.simpleName} bean '${sole.key}' has no ServletConfig, " +
                        "so Servlet.init was never called on it; it would answer the first request with " +
                        "no handler mappings, no message converters and no exception resolvers"
            }
            return sole?.key
        }
    }
}
