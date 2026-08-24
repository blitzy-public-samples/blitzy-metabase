/*
 * ============================================================================
 *  JacksonConfig — the mapper configuration that freezes the JSON contract
 * ============================================================================
 *
 *  Three settings, and a long list of settings deliberately NOT made. That ratio
 *  is the point of this file: the four `/api/bookmark` operations must answer
 *  byte-for-byte what the retained Clojure endpoints answer today, and almost
 *  every knob a mapper offers would change that. AAP §0.2.4 freezes the wire
 *  format; AAP §0.10.2 measures it exactly — the complete top-level key set,
 *  with no key added, dropped or renamed, and the JSON type of every value.
 *
 *  Two of the three are additions; the third is a REMOVAL of a Jackson default
 *  that quietly accepts input the retained schema rejects. A coercion that turns
 *  a malformed request into a successful one is the one class of default this
 *  file cannot leave alone, because nothing downstream can tell that it happened.
 *
 *  Why the file exists at all. `spring-boot-webmvc` does NOT bring Jackson
 *  (verified against the 4.1.0 POM), so `backend/bookmarks/build.gradle.kts`
 *  declares `spring-boot-jackson` and `jackson-module-kotlin` explicitly
 *  (AAP §0.6.1). Spring Boot 4.1.0 wires JACKSON 3, whose groups and packages
 *  are `tools.jackson.*`. Jackson 3 is a different library from Jackson 2 in
 *  package, builder shape and defaults, so every symbol below was read off the
 *  resolved 3.1.4 / 4.1.0 artifacts rather than recalled from Jackson 2:
 *
 *    - the customizer hook is `JsonMapperBuilderCustomizer`, whose single
 *      method takes a `JsonMapper.Builder`;
 *    - the ONLY property-inclusion API on Jackson 3's `MapperBuilder` is
 *      `changeDefaultPropertyInclusion(UnaryOperator<JsonInclude.Value>)` —
 *      there is no `setSerializationInclusion` and no `serializationInclusion`;
 *    - date behaviour moved out of `SerializationFeature` into `DateTimeFeature`
 *      (`WRITE_DATES_AS_TIMESTAMPS` is not a `SerializationFeature` member at
 *      all in 3.x), and it now defaults to OFF;
 *    - `FAIL_ON_UNKNOWN_PROPERTIES` now defaults to false, the opposite of
 *      Jackson 2.
 *
 *  The one apparent exception in the import list is not one. `JsonInclude` comes
 *  from the 2.x ANNOTATION package on purpose: Jackson 3's databind depends on
 *  annotations at that groupId, the host resolves them transitively to 2.21
 *  (`deps.edn:35-36` pins databind and core at 2.21.5, and no 2.21.5 release of
 *  annotations exists), and the child-first module loader delegates that package
 *  parent-first so the type is ONE type on both sides of the seam
 *  (AAP §0.4.4, §0.6.2). It is therefore neither shaded nor re-versioned here,
 *  and it is the same type the response DTOs in `web/dto/` already annotate with.
 *
 *  Seam position (AAP §0.2.4): this file needs none of the eight SPI types of
 *  the interop facade and references none, and it holds no reference of any kind
 *  — import, qualified name, local, signature or string literal — to the
 *  retained Clojure runtime. It declares no string literal at all, so the
 *  string-literal scan has nothing to find, and the bytecode constant-pool check
 *  sees only Spring, Jackson and Kotlin names.
 *
 *  Synchronous dispatch (AAP §0.7.3): no executor, no async support, no
 *  scheduler and no coroutine dispatcher is declared here. Serialization happens
 *  on the request thread, which is the thread carrying the retained per-request
 *  dynamic bindings.
 */

package metabase.bookmarks.config

import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import tools.jackson.databind.DeserializationFeature
import tools.jackson.module.kotlin.KotlinModule

/**
 * Configures the single Jackson 3 mapper the module's WebMVC JSON converter uses.
 *
 * Discovered by the component scan rooted at `metabase.bookmarks.BookmarksApplication`;
 * there is deliberately no `@ComponentScan`, no `@Import` and no manual registration.
 * `proxyBeanMethods = false` because nothing here calls another bean method, so the CGLIB
 * subclass Spring would otherwise create buys nothing (AAP §0.4.4). The root build applies
 * the Kotlin all-open/`spring` plugin, so this class is already non-final where proxying
 * *is* wanted — no hand-written `open` modifier belongs on it.
 *
 * ## Customizer, not a mapper bean — and why that is the safer of the two
 *
 * AAP §0.4.4 offers two shapes: contribute a builder customizer and let Boot build the
 * mapper, or declare the mapper outright. This file takes the customizer, because Boot's
 * own wiring — read out of the `spring-boot-jackson` and `spring-boot-http-converter`
 * 4.1.0 artifacts, not out of documentation — makes it strictly the lower-risk option:
 *
 *  - `JacksonAutoConfiguration.jsonMapperBuilder(List<JsonMapperBuilderCustomizer>,
 *    JsonFactory)` calls `JsonMapper.builder(factory)` and then applies every customizer
 *    bean, and `JacksonAutoConfiguration.jacksonJsonMapper(JsonMapper.Builder)` builds the
 *    mapper from it. Both are `@ConditionalOnMissingBean`.
 *  - `JacksonHttpMessageConvertersConfiguration` then injects THAT `JsonMapper` bean into
 *    the server message-converters customizer.
 *
 * So there is exactly one mapper in the context, the WebMVC JSON converter uses it, and
 * customizing its builder is the only way to reach that instance without replacing it.
 * Declaring an `ObjectMapper` bean here instead would satisfy the same
 * `@ConditionalOnMissingBean` and thereby silently discard everything else Boot
 * contributes to the builder — the `JsonFactory` bean, `JacksonComponentModule`, the mixin
 * module, the `ProblemDetail` mixin customizer and the Spring-aware handler instantiator —
 * which is a large surface to take responsibility for in exchange for nothing. Measured in
 * a context wired this way, the builder sees three customizer beans: Boot's two and this
 * one.
 *
 * The single-mapper property is what AAP §0.10.2 depends on: a second, differently
 * configured mapper would keep the null-dropping contract on some response paths and lose
 * it on others. `config/WebConfig.kt` obtains the configured instance by injecting
 * `tools.jackson.databind.json.JsonMapper` (or `ObjectMapper`, which it extends) — never
 * by constructing one.
 *
 * ## What is NOT configured here, and what each absence prevents
 *
 * Each of these is a real failure mode rather than an omission of convenience:
 *
 *  - **No `PropertyNamingStrategy`.** The wire names are literal and non-derivable:
 *    `item_id`, `card_type`, `is_remote_synced`, `authority_level`, `user_id`,
 *    `created_at`, the five `*_id` columns, `orderings`, and — the one that no strategy
 *    survives — the hyphenated `specific-errors` key in the validation error body that
 *    `web/BookmarkExceptionHandler.kt` produces. Any strategy, snake_case included,
 *    rewrites at least one of them. The DTOs fix each name with `@JsonProperty` on both
 *    the getter and the constructor parameter; a mapper-wide strategy would fight that.
 *  - **No date/time module and no date serializer.** `web/dto/BookmarkRowDto.kt` carries
 *    `created_at` as a `String` already rendered in the retained lexical format —
 *    offset-bearing on PostgreSQL and H2, offset-free on MySQL, per the ISO-8601 encoder
 *    at `src/metabase/server/middleware/json.clj:26-27` — so there is nothing here for a
 *    date module to do, and installing one could only put the per-engine lexical parity of
 *    AAP §0.10.2 at risk. Verified against the DTO rather than assumed; `exposed-java-time`
 *    exists for the COLUMN mapping in `db/`, never for JSON. `DateTimeFeature` is left at
 *    its 3.x defaults untouched.
 *  - **No visibility change.** `web/dto/BookmarkOrderingDto.kt` exposes non-null read
 *    accessors annotated `@get:JsonIgnore`. Enabling field or any-getter visibility would
 *    re-expose them as phantom JSON members, so the default visibility checker stands.
 *  - **No `FAIL_ON_UNKNOWN_PROPERTIES` change.** Jackson 3.1.4 defaults it to false
 *    (measured on the resolved artifact), and the retained request schemas are OPEN Malli
 *    maps — `[:map [:orderings BookmarkOrderings]]` and the element map at
 *    `src/metabase/bookmarks/api.clj:19-23,84-85` carry no `{:closed true}`, unlike the
 *    response schema at `src/metabase/bookmarks/models/bookmark.clj:35`. The default
 *    therefore looks right, but it is left at the default rather than pinned because
 *    AAP §0.10.2 is explicit that the error mapping is implemented FROM captured
 *    baselines: the differential full-response suite is the authority on what an extra
 *    member does, and if it shows a rejection this is where the pin belongs.
 *  - **No pretty printing, no `WRAP_ROOT_VALUE`, no default typing, no other feature
 *    flag.** Each is a parity risk with no upside; all three are off by default in 3.1.4
 *    and stay off.
 *  - **No `Content-Type` or other header decision.** `servlet/HostServletResponse.kt` owns
 *    every header, including omitting `Content-Type` entirely for a null body. Nothing
 *    here sets, adds or normalizes one.
 *
 * ## Why the contract lives in code rather than in `application.properties`
 *
 * The sibling `src/main/resources/application.properties` is frozen at four keys and
 * deliberately declares no `spring.jackson.*` key. That is not merely a division of
 * labour: Boot's `spring.jackson.default-property-inclusion` applies the chosen mode to
 * value inclusion AND content inclusion (both calls are visible in
 * `JacksonAutoConfiguration`), and content inclusion must stay at its default here — see
 * [bookmarksJsonMapperBuilderCustomizer]. The property could not express this contract,
 * so no property is added and this file is the single source of truth for it.
 *
 * ## Testing
 *
 * There is no `JacksonConfigTest`: AAP §0.4.1 fixes this module's test source set at four
 * classes. Serialization behaviour is asserted from `BookmarkControllerTest` through the
 * production dispatch path — key absence, `card_type` as a plain lowercase string, numeric
 * ids, an empty result as `[]`, constructor deserialization of the `PUT /ordering` body,
 * and the literal `errors` / `specific-errors` keys — and finally by the differential
 * full-response suite of AAP §0.10.2, which is the gate this file answers to.
 */
@Configuration(proxyBeanMethods = false)
class JacksonConfig {

    /**
     * Applies the module's three mandatory mapper settings to Boot's `JsonMapper.Builder`.
     *
     * ### 1. The Kotlin module — without it the `PUT` body cannot bind
     *
     * Jackson cannot bind a Kotlin data class through its primary constructor without
     * `tools.jackson.module.kotlin`, so `PUT /api/bookmark/ordering` would fail on every
     * request body it is given. `kotlin-reflect` is a declared dependency of this module
     * precisely so the module can read that constructor's parameter metadata.
     *
     * Registration is explicit, and has to be. `jackson-module-kotlin` 3.1.4 does ship a
     * `META-INF/services` descriptor, but Boot's `jsonMapperBuilder` calls plain
     * `JsonMapper.builder(factory)` — it never calls `findAndAddModules()` (read from the
     * method's bytecode) — so nothing would load the module on our behalf. Adding it here
     * rather than as a free-standing `JacksonModule` bean keeps both settings in one place
     * and out of any other mapper Boot might build.
     *
     * No `KotlinFeature` is toggled: the module is built from its own defaults, measured
     * on the resolved 3.1.4 artifact as `SingletonSupport` and `StrictNullChecks` enabled
     * and the rest disabled. `NullIsSameAsDefault` staying DISABLED is load-bearing — the
     * ordering DTO's members are nullable with defaults and guarded by `jakarta.validation`
     * constraints, so an explicit JSON null must survive binding as a null and be rejected
     * by the validator, producing the one error body `web/BookmarkExceptionHandler.kt`
     * translates. Enabling it would substitute the default instead and silence that path.
     *
     * ### 2. Value inclusion `NON_NULL` — a parity requirement, not tidiness
     *
     * `normalize-bookmark-result` drops nil-valued entries before projecting
     * (`src/metabase/bookmarks/models/bookmark.clj:50`), so the retained `GET` response
     * omits the key entirely rather than emitting a JSON null. That absence is asserted
     * from both directions by the retained tests — `contains?` on `display` and `type` at
     * `test/metabase/bookmarks/api_test.clj:28-31`, and an exact five-key expectation for a
     * fourteen-key input row at `test/metabase/bookmarks/models/bookmark_test.clj:27-31`.
     * So the five optional members of `web/dto/BookmarkResultDto.kt` must be ABSENT when
     * null, while its four required members always appear. Setting the default here, rather
     * than relying on the DTOs' own class-level annotations, is what AAP §0.4.4 assigns to
     * this file: a per-DTO approach drifts the moment a member or a DTO is added. The two
     * agree, so they cannot conflict.
     *
     * `withValueInclusion` alone, and content inclusion left at `USE_DEFAULTS`, is the
     * exact shape required. Content inclusion governs the elements of a `Map` or
     * `Collection`, and `NON_NULL` there would start discarding null values inside the
     * `errors` and `specific-errors` maps of the validation error body — a body compared
     * exactly by AAP §0.10.2. Root-level rendering is untouched either way, so an empty
     * result list still serializes as `[]` rather than being dropped.
     *
     * ### 3. `ACCEPT_FLOAT_AS_INT` disabled — the coercion that turns a 400 into a 204
     *
     * Jackson enables `DeserializationFeature.ACCEPT_FLOAT_AS_INT` by default, and it does
     * what it says: a JSON `1.5` bound to an integral target is TRUNCATED to `1` and
     * accepted. The retained schema does not accept it. `item_id` is `ms/PositiveInt`,
     * which is `[:int {:min 1}]` (`src/metabase/util/malli/schema.clj:138-146`) applied to
     * each element of `BookmarkOrderings` (`src/metabase/bookmarks/api.clj:19-23`), and a
     * Malli `:int` rejects a fractional number outright — so `PUT /api/bookmark/ordering`
     * with `{"orderings":[{"type":"card","item_id":1.5}]}` is a 400 today.
     *
     * Left enabled, this module answered 204 and PERSISTED an ordering row for item 1, an
     * item the caller never named. That is the worst shape a parity break can take: no
     * error anywhere, a success status, and a silently invented row. `jakarta.validation`
     * cannot catch it either — `@Positive` sees the `Long` 1 that Jackson already produced,
     * and 1 is positive.
     *
     * This is REST parity rather than general input hardening, and the distinction matters
     * for scope: nothing else about number binding is touched. `ACCEPT_FLOAT_AS_INT` is
     * disabled because the retained schema rejects that input; features that would reject
     * input the retained schema ACCEPTS are deliberately left alone, exactly as the
     * inclusion list above leaves `FAIL_ON_UNKNOWN_PROPERTIES` at its default.
     *
     * Disabled on the builder rather than fixed in the DTO because the mapper is where the
     * coercion happens: by the time a DTO constructor runs, the fractional value is already
     * gone. Spring wraps the resulting Jackson failure in `HttpMessageNotReadableException`,
     * which `web/BookmarkExceptionHandler.kt` already translates into the same 400
     * validation body as any other unreadable body, so no exception handling changes with
     * this setting.
     *
     * ### Ordering
     *
     * Boot's own `StandardJsonMapperBuilderCustomizer` reports order 0, and this bean is
     * ordered last, so these settings are applied after anything Boot derives from
     * `spring.jackson.*`. No such property is set today — see the class documentation — so
     * the ordering changes nothing observable now; it is declared explicitly so that it
     * stays deterministic rather than resting on how an unordered bean happens to sort.
     * Made observable on purpose during validation: with a
     * `spring.jackson.default-property-inclusion` property present, the resulting mapper
     * still reports `NON_NULL` value inclusion, which is the assertion that would fail if
     * this bean ran first.
     *
     * @return the customizer Boot applies to the one `JsonMapper.Builder` in the context.
     */
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun bookmarksJsonMapperBuilderCustomizer(): JsonMapperBuilderCustomizer =
        JsonMapperBuilderCustomizer { builder ->
            builder.addModule(KotlinModule.Builder().build())
            builder.changeDefaultPropertyInclusion { inclusion ->
                inclusion.withValueInclusion(JsonInclude.Include.NON_NULL)
            }
            builder.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        }
}
