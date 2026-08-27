/*
 * ============================================================================
 *  WebConfig — the additive WebMVC adjustments, and the far longer list of
 *  adjustments deliberately not made
 * ============================================================================
 *
 *  Three overrides and one bean. Two of the overrides only *hold* something
 *  already true, which is not an admission of redundancy: the three concerns AAP
 *  §0.4.4 assigns to this file — message converters, validator wiring and
 *  exception-resolver order — each decide part of the frozen `/api/bookmark`
 *  wire format (AAP §0.2.4, §0.10.2), and two of the three are decided correctly
 *  by Spring Boot's own auto-configuration. The engineering question is therefore
 *  not "what should this file configure" but "what must stop being silently true
 *  before the module answers a request wrongly", and for those two the answer is
 *  a fail-fast check, not a re-registration.
 *
 *  The bean is the third of those concerns, validator wiring, and it is declared
 *  rather than held for a reason that is not about the wire format at all: Boot's
 *  own validator bean interpolates constraint messages through Hibernate
 *  Validator's default interpolator, which requires a Jakarta EL implementation
 *  on the classpath — and the EL implementation Boot supplies is a Tomcat
 *  artifact that AAP §0.10.3 forbids inside the child loader. Declaring the
 *  validator with an EL-free interpolator is what lets the artifact go, without
 *  changing a single byte of the validation-400 body. See [WebConfig.defaultValidator].
 *
 *  The third override is a genuine change, and it is here because a Boot
 *  default DIVERGES from the retained stack rather than agreeing with it:
 *  content negotiation. `wrap-streamed-json-response*` serializes a collection
 *  body and labels it `application/json; charset=utf-8` without ever reading
 *  the request's `Accept` header (`src/metabase/server/middleware/json.clj:56-68`),
 *  so the retained endpoints answer 200 JSON for every `Accept` value there is.
 *  Boot's default manager honours `Accept`, which turned `Accept: text/plain`
 *  into a 406 — and, on `POST`, a 406 raised AFTER the row had been inserted.
 *  See [configureContentNegotiation].
 *
 *  Every claim about Boot's behaviour below was measured against the resolved
 *  4.1.0 / 7.0.8 artifacts and against a live module context, never recalled:
 *  Boot 4 modularized auto-configuration into per-module artifacts and moved
 *  several class names, and Spring Framework 7 replaced the converter-list
 *  callbacks with a builder, so a remembered API here would compile against
 *  something that no longer exists or, worse, against a deprecated overload
 *  that quietly does something else.
 *
 *  Seam position (AAP §0.2.4). This file names none of the eight interop SPI
 *  types — it needs none of them — and no retained-runtime type at all, in
 *  code or in a string literal. Provenance for retained behaviour is cited the
 *  way a human reads it, as a file and a line range, which is also why the
 *  bytecode constant-pool check and the string-literal scan have nothing to
 *  find here.
 *
 *  Synchronous dispatch (AAP §0.7.3). Nothing below declares an executor, an
 *  async timeout, a scheduler or a coroutine dispatcher, and the one
 *  `WebMvcConfigurer` callback that could introduce asynchronous dispatch is
 *  left un-overridden on purpose (see the class documentation). Serialization
 *  and validation both happen on the request thread — the thread carrying the
 *  retained per-request dynamic bindings the boundary facade reads.
 *
 *  No user-specified rules exist for this project: `review_rules` reports "No
 *  user rules provided.", one line, the whole document (AAP §0.8, §0.11.2).
 *  Nothing here is written on a rule's behalf and none is invented; their
 *  absence is not licence to lower the bar, so what binds instead is the plan
 *  and enterprise-standard Spring Boot 4 / Kotlin practice: one focused
 *  configurer, constructor injection, no field injection, no `lateinit`, and a
 *  recorded reason for every override and every omission.
 */

package metabase.bookmarks.config

import java.nio.charset.StandardCharsets
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanDefinition
import org.springframework.boot.validation.autoconfigure.ValidationConfigurationCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Role
import org.springframework.http.MediaType
import org.springframework.http.converter.AbstractJacksonHttpMessageConverter
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.HttpMessageConverters
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver
import tools.jackson.databind.json.JsonMapper

/**
 * Additive WebMVC configuration for the ported `/api/bookmark` module.
 *
 * Discovered by the component scan rooted at `metabase.bookmarks.BookmarksApplication`; there is
 * deliberately no `@ComponentScan`, no `@Import` and no manual registration. The root build applies
 * the Kotlin all-open/`spring` plugin, so the class is already non-final where proxying *is* wanted
 * — no hand-written `open` modifier belongs on it.
 *
 * `proxyBeanMethods = false` stays, and now that this class declares one `@Bean` method that is a
 * statement worth making rather than a triviality. The CGLIB subclass exists for exactly one
 * purpose: to make an inter-bean method call — one `@Bean` method invoking another on `this` —
 * return the singleton instead of a second instance. [defaultValidator] is called by nobody in this
 * class, takes its only collaborator as a parameter, and is a singleton by the container's own
 * bookkeeping, so the proxy would add a class-generation step and a subclass to every stack trace
 * and change nothing observable. Adding a second `@Bean` method that calls the first is the one
 * change that would require revisiting this (AAP §0.4.4).
 *
 * ## The constraint that governs the whole file: additive, never a replacement
 *
 * This is a [WebMvcConfigurer], and it must never become an `@EnableWebMvc` configuration.
 * That annotation switches Boot's `WebMvcAutoConfiguration` **off**, and the entire design of AAP
 * §0.4.4 depends on it being **on**: `BookmarksApplication` runs a real `SpringApplication` with
 * `WebApplicationType.SERVLET` precisely so that the dispatcher-servlet, WebMVC, Jackson and
 * validation auto-configurations all apply. Without them, `application.properties` would not be
 * bound, the validator and the message converters would have to be hand-registered, and
 * `@RestControllerAdvice` would depend on a hand-wired exception-resolver chain — each of them a
 * component the REST-parity gate measures directly, and each then parity-by-hand rather than
 * parity-by-construction.
 *
 * ## The three assigned concerns, and the measured state of each
 *
 * Measured in a booted module context, with the module's own dependency set — `spring-boot`,
 * `spring-boot-autoconfigure`, `spring-boot-web-server`, `spring-boot-webmvc`,
 * `spring-boot-jackson`, `spring-boot-starter-validation`, and `spring-boot-http-converter`, which
 * arrives transitively through `spring-boot-webmvc` and is where Boot 4 keeps the converter
 * auto-configuration:
 *
 *  1. **Message converters.** Boot's `StringHttpMessageConvertersCustomizer` builds a
 *     `StringHttpMessageConverter` over `HttpMessageConvertersProperties.stringEncodingCharset`,
 *     whose field default is UTF-8, and calls `setWriteAcceptCharset(false)` on it. Boot's
 *     `JacksonJsonHttpMessageConvertersCustomizer` builds the JSON converter over the context's
 *     single `JsonMapper` bean — the one [JacksonConfig] configures — and the converter the
 *     handler adapter ends up holding is backed by that very instance. Both facts are correct and
 *     both are load-bearing, so [configureMessageConverters] holds them rather than restating
 *     them.
 *  2. **Validator wiring.** Boot's `ValidationAutoConfiguration` would contribute
 *     `defaultValidator`, a `LocalValidatorFactoryBean` over the child-loaded Hibernate Validator,
 *     and Boot's WebMVC configuration wraps whichever `jakarta.validation.Validator` bean it finds
 *     in a `ValidatorAdapter` that the request-mapping handler adapter's binding initializer uses.
 *     So `@Valid @RequestBody` raises `MethodArgumentNotValidException`, which is the single
 *     translation path `web/BookmarkExceptionHandler.kt` declares for that body. This file now
 *     declares that bean itself — [defaultValidator] — for the one reason recorded there: to fix a
 *     message interpolator that cannot evaluate an expression language, so that no Jakarta EL
 *     implementation has to be packaged in the child artifact (QA finding S7-2). Everything else
 *     about the wiring is unchanged, including the bean name, so Boot's
 *     `@ConditionalOnMissingBean(jakarta.validation.Validator)` backs off cleanly and its
 *     `PrimaryDefaultValidatorPostProcessor` still marks the bean primary.
 *
 *     `getValidator` remains **not** overridden: returning anything from it replaces Boot's
 *     adapter, and returning `null` is an empty override that advertises an intent that does not
 *     exist. Just as important, nothing here performs a Jakarta Validation *provider* lookup of its
 *     own — [defaultValidator] hands Spring a factory bean and lets Spring do the lookup, exactly
 *     as Boot's own bean does. That lookup consults the thread context class loader, a child-only
 *     Hibernate Validator is invisible from the parent loader, and the host installs the module
 *     loader as thread context class loader around `init` and around every dispatch — so the lookup
 *     must stay where Spring does it, on a thread that has already been prepared, and never be
 *     moved onto one that has not.
 *  3. **Exception-resolver order.** The chain Boot builds is
 *     `[ExceptionHandlerExceptionResolver, ResponseStatusExceptionResolver,
 *     DefaultHandlerExceptionResolver]`, so `@RestControllerAdvice` already wins. [
 *     extendHandlerExceptionResolvers] holds that and adds nothing.
 *
 * ## What is NOT configured here, and what each absence prevents
 *
 * In this file the omissions carry as much weight as the additions, so each is recorded with the
 * failure it prevents rather than left to be inferred:
 *
 *  - **No `@EnableWebMvc`.** See above. This is the one that quietly destroys the design.
 *  - **No `configureHandlerExceptionResolvers`.** It *replaces* the whole chain, where
 *    `extendHandlerExceptionResolvers` *adds* to it. Choosing the wrong one silently disables the
 *    advice, and every error path then returns Spring's default body instead of the frozen wire
 *    text.
 *  - **No catch-all resolver, no `ResponseEntityExceptionHandler`-derived advice, no
 *    `@ControllerAdvice` of this file's own, no error-page mechanism and no `BasicErrorController`
 *    contributed from here.** An unexpected failure **must** escape `DispatcherServlet.service` so
 *    that the retained outer exception middleware produces the 500 it produces today, with the
 *    status, body shape and security headers of `src/metabase/server/middleware/exceptions.clj:29-62`.
 *    Swallowing it here would change that contract silently.
 *  - **No servlet, filter or servlet-context registration** — no `ServletWebServerFactory`, no
 *    `ServletRegistrationBean`, no `FilterRegistrationBean`, no `ServletContextInitializer`.
 *    `servlet/NoOpWebServerFactory.kt` is the sole factory and performs the single
 *    `Servlet.init(ServletConfig)`, and the Tomcat starter is excluded so no real factory can be
 *    auto-configured in its place. A second registration would double-register the dispatcher
 *    servlet or bind a listener inside the host's JVM.
 *  - **No header, `Content-Type` or charset-suffix manipulation, and no `HandlerInterceptor` or
 *    `Filter`.** `servlet/HostServletResponse.kt` owns every header string, including omitting
 *    `Content-Type` entirely for a null body, and it emits every header it was given other than
 *    `Content-Length` and `Transfer-Encoding` — so a header introduced here would reach the wire
 *    and fail the allow-list comparison of AAP §0.10.2. The retained fallback this reproduces is
 *    `src/metabase/server/middleware/misc.clj:36-41`, which sets `text/plain` for a `String` body
 *    and `application/json; charset=utf-8` otherwise, and only when the header is absent.
 *  - **No async, executor, scheduler or coroutine anything** — `configureAsyncSupport` is not
 *    overridden, no task executor or async timeout is set, and no future, thread pool or
 *    `WebAsyncTask` appears. The acting principal is resolved from thread-local dynamic bindings
 *    established per request by the retained session middleware
 *    (`src/metabase/server/middleware/session.clj:385`), and the facade must run on that thread:
 *    a thread hop does not lose the request, it loses the *principal*, and the symptom is a wrong
 *    permission answer rather than an exception (AAP §0.7.3). `servlet/HostServletRequest.kt`
 *    reinforces this by reporting async as unsupported.
 *  - **No method-level validation and no `MethodValidationPostProcessor` contributed from here.**
 *    It would introduce `ConstraintViolationException` paths that `web/BookmarkExceptionHandler.kt`
 *    does not declare, and those would escape as 500s. (Boot's own filtered post-processor is
 *    present but its pointcut is `@Validated`, which no bookmarks bean carries, so no such path
 *    exists.)
 *  - **No content-negotiation STRATEGY** — no parameter strategy, no path-extension strategy and no
 *    `mediaType` mapping. The `Accept` header is not merely deprioritized below one of those, it is
 *    ignored outright; see [configureContentNegotiation], which is the third override and the one
 *    that reproduces a retained behaviour rather than holding a Boot default.
 *  - **No path-matching or trailing-slash configuration.** The retained router rewrites the request
 *    path to the prefix-relative remainder (`src/metabase/api/util/handlers.clj:18-25`) and
 *    `servlet/HostServletRequest.kt` presents the request as though the dispatcher were mapped at
 *    the root wildcard, with an empty context path and an empty servlet path, so the request URI is
 *    the relative path itself. All four mappings are written against that relative form, and altering path
 *    matching from here is the fastest way to produce 404 on every endpoint (AAP §0.7.4).
 *  - **No CORS registration, no view controllers, no view resolver, no resource-handler addition
 *    and no default-servlet handler** — and, in particular, **no fallback handler for unmatched
 *    paths**. The host's scope guard matches a request against the four operations the module
 *    publishes and passes anything unmatched straight through, so that a narrowly-scoped token
 *    keeps receiving today's answer rather than a new 403; a fallback here would turn that
 *    pass-through into a response.
 *  - **No security configuration.** Authentication is the host's auth wrapper, the OAuth scope
 *    check is re-applied by the host per matched operation, and authorization is the boundary
 *    facade. Nothing security-related belongs in this file.
 *  - **No `spring.*` property.** The sibling `src/main/resources/application.properties` is frozen
 *    at four keys, so anything that would otherwise be a property has to be expressed as code here
 *    — which is why this file exists at all, and why no fifth key was added to reach any of the
 *    behaviour above.
 *
 * ## Two behaviours this file cannot reach, recorded so they are not lost
 *
 * Both were found by dispatching through the real servlet in a booted context, and both belong to
 * the module's normalization of unmatched requests rather than to WebMVC configuration — a
 * configurer cannot un-register either of them, and the alternative (a fifth property key, or an
 * auto-configuration exclusion) is outside this file:
 *
 *  1. Boot's error auto-configuration maps a controller at `/error`, so a request for that path
 *     under the prefix is answered by it instead of falling through as an unmatched path.
 *  2. Boot's static-resource handler is mapped at the catch-all pattern with lowest precedence, so
 *     an unmatched path under the prefix is answered `404` with a `text/plain` body naming the
 *     missing static resource, and an unmatched *method* on a matched path is answered `405` with
 *     an `Allow` header and a `text/plain` body.
 *
 * Neither is a defect in this file, and neither is fixed from here. They are captured for the
 * differential full-response suite of AAP §0.10.2, which is where the retained answer for those
 * requests is the authority.
 *
 * ## Testing
 *
 * There is no `WebConfigTest`: AAP §0.4.1 fixes this module's test source set at four classes.
 * What this file guarantees is asserted where it is observable — `BookmarkControllerTest` drives
 * all four routes and every error path through the production dispatch route, asserting the
 * unquoted `text/plain` bodies, the `errors` / `specific-errors` JSON body, the empty-bodied 204s,
 * the absence of any header outside the allow-list, and that an unexpected exception escapes rather
 * than becoming a rendered 500 — and finally by the differential full-response suite, which is the
 * gate this file answers to.
 */
@Configuration(proxyBeanMethods = false)
class WebConfig(
    /**
     * The one configured Jackson mapper in this context, injected rather than constructed.
     *
     * [JacksonConfig] contributes a builder customizer instead of a mapper bean, so Boot builds
     * exactly one mapper and every WebMVC JSON converter is handed that instance. Injecting it by
     * its precise bean type is what lets [configureMessageConverters] compare by reference rather
     * than by configuration, which is the only comparison that actually rules out a second mapper.
     * Constructing one here would defeat the entire point.
     */
    private val jsonMapper: JsonMapper,
) : WebMvcConfigurer {

    /**
     * The module's Jakarta Validation validator, with a message interpolator that cannot evaluate
     * an expression language.
     *
     * ## Why this bean exists at all
     *
     * QA finding S7-2. `spring-boot-starter-validation:4.1.0` reaches
     * `org.apache.tomcat.embed:tomcat-embed-el:11.0.22` through `spring-boot-validation`, and the
     * Shadow plugin folded 107 `org.apache.el` and 63 `jakarta.el` classes into the child
     * artifact, where child-first delegation made `org.apache.el.ExpressionFactoryImpl` the copy
     * that loads. AAP §0.10.3 admits no such artifact: the Scope A audit asserts this module's
     * `runtimeClasspath` "contains no Tomcat artifact, no Logback artifact, and exactly one Jakarta
     * Servlet API at 6.1.0". `backend/bookmarks/build.gradle.kts` now excludes the
     * `org.apache.tomcat.embed` group outright, and Hibernate Validator's default interpolator —
     * `ResourceBundleMessageInterpolator` — needs Jakarta EL to construct. This bean is what makes
     * that removal a decision rather than a breakage.
     *
     * ## Why `ParameterMessageInterpolator` is the right replacement and not a downgrade
     *
     * It ships inside `hibernate-validator` itself, so nothing is added to the artifact to get it —
     * that is precisely the property that made it preferable to declaring a non-Tomcat EL engine
     * such as `org.glassfish.expressly:expressly`, which would have put an unused expression
     * evaluator back in the child loader under a different coordinate. It is also
     * `AbstractMessageInterpolator`-derived, so it still resolves a `{key}` message against the
     * constraint resource bundles and still substitutes constraint attributes (`{min}`, `{value}`);
     * the single capability it drops is `${...}` EL evaluation.
     *
     * Nothing in this module uses that capability. Every constraint declares a LITERAL message —
     * `MESSAGE_TYPE_REQUIRED`, `MESSAGE_TYPE_INVALID`, `MESSAGE_ITEM_ID_REQUIRED`,
     * `MESSAGE_ITEM_ID_POSITIVE` in `web/dto/BookmarkOrderingDto.kt` and
     * `MESSAGE_ORDERINGS_REQUIRED` in `web/dto/ReorderRequest.kt` — none of which contains a brace
     * or a `$`, and `web/BookmarkExceptionHandler.kt` prefers its own per-path text over the
     * constraint message in any case, falling back to the interpolated message only for a path it
     * does not know. So the frozen validation-400 body of AAP §0.10.2 is unchanged by construction,
     * and `BookmarkControllerTest` measures that rather than leaving it argued.
     *
     * Fixing the interpolator in code, rather than relying on Boot's `MessageInterpolatorFactory`
     * falling back to this same class when EL is absent, is the point of declaring the bean:
     * the fallback is exception-driven and classpath-dependent, so EL interpolation would silently
     * return the day any artifact reintroduced `jakarta.el`. Stated here, it cannot — which is the
     * security property, not merely the packaging one, since an interpolated `${...}` in a
     * constraint message is an expression-evaluation surface reachable from request validation.
     *
     * ## What is deliberately identical to the bean this replaces
     *
     *  - **The bean name.** `defaultValidator` is the name Boot's
     *    `@ConditionalOnMissingBean(jakarta.validation.Validator)` looks past and the literal name
     *    its `PrimaryDefaultValidatorPostProcessor` marks primary, which is what keeps
     *    `defaultValidator` unambiguous against WebMVC's own `mvcValidator` bean. Renaming the
     *    method would silently change both.
     *  - **The type.** `LocalValidatorFactoryBean`, so Spring performs the provider lookup on the
     *    prepared thread and `ValidatorAdapter` wraps it exactly as before.
     *  - **The customizer contract.** Any `ValidationConfigurationCustomizer` bean is applied to the
     *    Jakarta `Configuration`, in order, as Boot's bean does. No such bean exists in this context
     *    today; wiring it anyway is what stops a future one from being silently ignored. Spring
     *    applies this initializer *after* the interpolator above, so a customizer can still override
     *    the interpolator deliberately — and only deliberately.
     *  - **`ROLE_INFRASTRUCTURE`.** Framework plumbing rather than an application bean, as Boot
     *    declares it.
     *
     * The one thing NOT carried over is Boot's `MessageInterpolatorFactory`, whose
     * `MessageSourceMessageInterpolator` wrapper resolves `{key}` against the Spring `MessageSource`
     * before delegating. It is package-private and cannot be reconstructed here, and it is
     * immaterial: this context registers no message bundle, and no constraint message in this module
     * is a bundle key.
     *
     * @param validationConfigurationCustomizers every `ValidationConfigurationCustomizer` bean in
     *   this context, resolved lazily and in order when the factory bean initializes.
     * @return the validator bean WebMVC binds `@Valid @RequestBody` against.
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    fun defaultValidator(
        validationConfigurationCustomizers: ObjectProvider<ValidationConfigurationCustomizer>,
    ): LocalValidatorFactoryBean {
        val validator = LocalValidatorFactoryBean()
        validator.messageInterpolator = ParameterMessageInterpolator()
        validator.setConfigurationInitializer { configuration ->
            validationConfigurationCustomizers.orderedStream().forEach { customizer ->
                customizer.customize(configuration)
            }
        }
        LOGGER.info(
            "Bookmarks module validator configured with {}: constraint messages are interpolated without a " +
                "Jakarta EL engine, so no Tomcat EL artifact is packaged in the child loader (QA finding " +
                "S7-2). Every constraint in this module declares a literal message, so no expression is " +
                "interpolated and the validation-400 body is unchanged.",
            ParameterMessageInterpolator::class.java.name,
        )
        return validator
    }

    /**
     * Ignores the request's `Accept` header entirely and fixes `application/json` as the one
     * acceptable response type — which is what the retained stack does.
     *
     * ## The retained behaviour this reproduces
     *
     * The retained `/api/bookmark` endpoints negotiate nothing. `wrap-streamed-json-response*`
     * serializes ANY collection body and labels it `application/json; charset=utf-8`
     * (`src/metabase/server/middleware/json.clj:56-68`), `add-content-type*` labels anything else
     * that arrives unlabelled (`src/metabase/server/middleware/misc.clj:36-41`), and neither reads
     * `Accept` — nor does anything between the Jetty adapter and
     * `src/metabase/bookmarks/api.clj:37-87`. So `GET /api/bookmark` with `Accept: text/plain`, with
     * `Accept: application/xml`, with the wildcard `Accept` and with no `Accept` at all are four
     * requests with one answer: **200**, JSON.
     *
     * ## What Boot's default did instead, and why it was worse than a wrong header
     *
     * Left alone, `WebMvcAutoConfiguration` builds a manager holding
     * `HeaderContentNegotiationStrategy`, and the four handler methods declare no `produces`. So the
     * acceptable types became whatever the client asked for, and
     * `AbstractMessageConverterMethodProcessor` found no Jackson converter compatible with
     * `text/plain` or `application/xml` and raised `HttpMediaTypeNotAcceptableException` — a **406**
     * carrying a Spring-authored `text/plain` body and an `Accept` RESPONSE header the retained stack
     * never sets, which is two further parity failures on top of the status.
     *
     * The `POST` case is the one that makes this a correctness bug rather than a formatting one. That
     * exception is raised on the way OUT, after the handler method has returned — so the bookmark row
     * was already inserted and committed, and the caller was told the request failed. A client
     * retrying on 406 then hits the duplicate-create 400, and no sequence of responses tells it that
     * its first request had in fact succeeded.
     *
     * ## Why these two settings, and why nothing else
     *
     *  - `ignoreAcceptHeader(true)` removes `HeaderContentNegotiationStrategy` from the manager. It is
     *    the header, and only the header, that has to stop being consulted.
     *  - `defaultContentType(APPLICATION_JSON)` supplies the `FixedContentNegotiationStrategy` that
     *    then answers every resolution with `application/json`. It is not optional: with the header
     *    strategy removed and no default, the manager holds NO strategy, `resolveMediaTypes` returns
     *    the "accept everything" list, and the selected type would fall to whichever converter came
     *    first — a decision left to converter order rather than made here.
     *
     * No `favorParameter`, no `mediaType` mapping and no `strategy` of this file's own: each would
     * introduce a way for a request to influence the response media type, which is precisely the
     * influence the retained stack does not give it. `PathExtensionContentNegotiationStrategy` is
     * gone in Spring 6+ and is not reintroduced.
     *
     * ## What this does NOT change — checked, not assumed
     *
     * The two response paths that name their own media type are untouched, because
     * `writeWithMessageConverters` uses a concrete `Content-Type` already set on the response and
     * consults the negotiation manager only when there is none. So
     * `web/BookmarkExceptionHandler.plainText` still emits `Not found.`,
     * `You don't have permissions to do that.` and `Bookmark already exists` as raw `text/plain`,
     * and the validation body still emits `application/json`. `BookmarkControllerTest` asserts both,
     * under a hostile `Accept`, so the claim is measured rather than reasoned.
     *
     * The two 204s are untouched as well: a `ResponseEntity<Void>` selects no converter, so no
     * negotiation happens on that path at all.
     *
     * @param configurer the negotiation configurer Boot will build its `ContentNegotiationManager`
     *   from.
     */
    override fun configureContentNegotiation(configurer: ContentNegotiationConfigurer) {
        configurer.ignoreAcceptHeader(true)
        configurer.defaultContentType(MediaType.APPLICATION_JSON)
        LOGGER.info(
            "Bookmarks module content negotiation fixed: the request Accept header is ignored and " +
                "{} is the single default content type, reproducing the retained stack, which " +
                "serializes and labels a response body without reading Accept.",
            MediaType.APPLICATION_JSON_VALUE,
        )
    }

    /**
     * Holds the two converter properties the wire format depends on, and registers nothing.
     *
     * This is the current Spring Framework 7 callback; the two `List`-based overloads it replaced
     * are deprecated, and one of them replaces the default converter set outright. The consumer
     * registered below is composed onto any consumer already registered — Spring composes them
     * with `Consumer.andThen` — and runs when the converter list is built, so it observes the final
     * list including everything Boot's own customizers contributed. It adds no converter, removes
     * none, and reorders none.
     *
     * **Why a plain-text writer decides an error contract.** The advice returns its 400, 403 and
     * 404 bodies as a `String` with an explicit `text/plain` content type, reproducing what
     * `src/metabase/api/common.clj:142-149` and
     * `src/metabase/server/middleware/exceptions.clj:29-62` produce today: a non-500 status whose
     * message *is* the body. If a `String` were written by the JSON converter instead, the body
     * would arrive wrapped in JSON quotes — a REST-parity failure rather than a formatting detail.
     * So a `text/plain`-capable `StringHttpMessageConverter` must exist, and its absence is fatal.
     *
     * **Why the two properties are set rather than asserted.** UTF-8 is not the framework default:
     * `StringHttpMessageConverter`'s own default charset is ISO-8859-1 and the UTF-8 comes from
     * Boot's customizer, which also disables the `Accept-Charset` response header. The header
     * matters because the retained stack never sets one and AAP §0.10.2 compares responses against
     * a named header allow-list, so one extra header is a parity failure. Both values are therefore
     * assigned here: the write flag has a setter and no getter, so assignment is the only way to
     * *hold* it without reflection, and assigning a value that already holds is idempotent. It also
     * removes the module's dependence on a Boot default and on an external
     * `spring.http.converters.*` property that could otherwise re-encode a frozen response.
     *
     * **Why the mapper is asserted rather than repaired.** A converter serializing through a mapper
     * this context did not configure would keep the null-dropping contract of
     * `src/metabase/bookmarks/models/bookmark.clj:50` on some responses and lose it on others —
     * the classic two-mapper failure, and one that is invisible in a passing test that happens to
     * exercise the other path. Repairing it from here would mean replacing a converter Boot chose,
     * which hides the cause; failing at startup names it. Verification showed a single mapper in
     * use, so this branch is a guard, not a workaround.
     *
     * @param builder the server-side converter builder Boot has already contributed to.
     */
    override fun configureMessageConverters(builder: HttpMessageConverters.ServerBuilder) {
        builder.configureMessageConvertersList { converters -> freezeWireConverters(converters) }
    }

    /**
     * Holds the one ordering property that keeps `@RestControllerAdvice` in charge, and adds nothing.
     *
     * This callback *extends* the chain — it is invoked after the default resolvers have been added
     * — so reading the list here is the only way to see what will actually resolve an exception,
     * and adding nothing is what keeps an unexpected failure escaping to the retained 500 path.
     * Its replacing counterpart is never used; see the class documentation.
     *
     * The advice must come first, and the assertion is deliberately that strict rather than merely
     * "present". `DefaultHandlerExceptionResolver` handles `MethodArgumentNotValidException` and
     * `HttpMessageNotReadableException` itself, answering with an empty-bodied 400 — so any
     * resolver placed ahead of the advice can strip the `errors` / `specific-errors` body that
     * replaced the retained Malli response without any other symptom. That is the failure this
     * design is most exposed to, it presents as a passing startup and a wrong body, and it is
     * cheaper to fail on at startup than to reason about per request.
     *
     * @param resolvers the resolver chain, already populated with Boot's defaults. Read only.
     */
    override fun extendHandlerExceptionResolvers(resolvers: MutableList<HandlerExceptionResolver>) {
        val advicePosition = resolvers.indexOfFirst { resolver ->
            resolver is ExceptionHandlerExceptionResolver
        }
        if (advicePosition == FIRST_RESOLVER) {
            LOGGER.info(
                "Bookmarks module exception handling verified: the controller-advice resolver is first of " +
                    "{} resolver(s) ({}), and nothing was added, so an unexpected failure still escapes " +
                    "dispatch to the host's own error handling.",
                resolvers.size,
                resolvers.joinToString { resolver -> resolver.javaClass.simpleName },
            )
            return
        }
        throw IllegalStateException(
            buildString {
                append("The bookmarks module's exception-resolver chain would not give ")
                append(ExceptionHandlerExceptionResolver::class.java.simpleName)
                append(" the first attempt at an exception: ")
                append(
                    if (advicePosition < FIRST_RESOLVER) {
                        "it is absent altogether, so the module's @RestControllerAdvice would never run and " +
                            "every /api/bookmark error path would answer with a framework default body"
                    } else {
                        "it sits at position $advicePosition, behind " +
                            resolvers.take(advicePosition).joinToString { it.javaClass.name } +
                            ", which can answer a validation failure with an empty-bodied 400 before the " +
                            "advice sees it"
                    },
                )
                append(". The chain Boot built was: ")
                append(resolvers.joinToString { it.javaClass.name })
                append(". This is a wiring fault in backend/bookmarks, not a request-time error.")
            },
        )
    }

    /**
     * Applies both converter invariants to the fully built list, reporting every failure at once.
     *
     * Both are checked before anything is thrown, because a diagnostic that stops at the first
     * problem sends the reader back for a second run to learn the second.
     */
    private fun freezeWireConverters(converters: List<HttpMessageConverter<*>>) {
        val failures = mutableListOf<String>()
        val plainTextWriters = normalizePlainTextWriters(converters, failures)
        val jsonWriters = verifySingleMapper(converters, failures)

        if (failures.isEmpty()) {
            LOGGER.info(
                "Bookmarks module message converters verified: {} plain-text writer(s) at UTF-8 with no " +
                    "Accept-Charset header and {} JSON writer(s) on the single configured mapper, of {} " +
                    "converter(s) in the built list. None was added, removed or reordered.",
                plainTextWriters,
                jsonWriters,
                converters.size,
            )
            return
        }
        throw IllegalStateException(
            failures.joinToString(
                separator = "\n  - ",
                prefix = "The bookmarks module cannot answer /api/bookmark in the frozen response format " +
                    "(${failures.size} failed converter invariant(s)):\n  - ",
                postfix = "\nThe converter list built for this context was: " +
                    converters.joinToString { it.javaClass.name } +
                    ".\nThis is a wiring fault in backend/bookmarks, not a request-time error.",
            ),
        )
    }

    /**
     * Requires a `text/plain`-capable `String` writer and pins its charset and `Accept-Charset`
     * behaviour.
     *
     * @return how many such writers were found and normalized.
     */
    private fun normalizePlainTextWriters(
        converters: List<HttpMessageConverter<*>>,
        failures: MutableList<String>,
    ): Int {
        val plainTextWriters = converters
            .filterIsInstance<StringHttpMessageConverter>()
            .filter { converter ->
                converter.supportedMediaTypes.any { supported -> supported.includes(MediaType.TEXT_PLAIN) }
            }
        if (plainTextWriters.isEmpty()) {
            failures += "no String converter able to write text/plain is registered, so a String return " +
                "value would fall to the JSON converter and the duplicate-create, permission-denied and " +
                "not-found bodies would arrive wrapped in JSON quotes instead of raw"
            return 0
        }
        plainTextWriters.forEach { converter ->
            converter.defaultCharset = StandardCharsets.UTF_8
            converter.setWriteAcceptCharset(false)
        }
        return plainTextWriters.size
    }

    /**
     * Requires at least one Jackson writer, and requires every one of them to use [jsonMapper].
     *
     * @return how many Jackson writers were found.
     */
    private fun verifySingleMapper(
        converters: List<HttpMessageConverter<*>>,
        failures: MutableList<String>,
    ): Int {
        val jsonWriters = converters.filterIsInstance<AbstractJacksonHttpMessageConverter<*>>()
        if (jsonWriters.isEmpty()) {
            failures += "no Jackson converter is registered, so no /api/bookmark response body and no " +
                "validation error body could be serialized at all"
            return 0
        }
        val foreign = jsonWriters.filter { converter -> converter.mapper !== jsonMapper }
        if (foreign.isNotEmpty()) {
            failures += "${foreign.size} of ${jsonWriters.size} Jackson converter(s) " +
                "(${foreign.joinToString { it.javaClass.name }}) serialize through a mapper this context " +
                "did not configure, so the key-omission contract that reproduces the retained response " +
                "would hold on some responses and be lost on others"
        }
        return jsonWriters.size
    }

    private companion object {

        /** The only acceptable position for the controller-advice resolver. */
        private const val FIRST_RESOLVER: Int = 0

        private val LOGGER: Logger = LoggerFactory.getLogger(WebConfig::class.java)
    }
}
