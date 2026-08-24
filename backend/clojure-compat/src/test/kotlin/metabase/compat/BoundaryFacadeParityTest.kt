/*
 * backend/clojure-compat/src/test/kotlin/metabase/compat/BoundaryFacadeParityTest.kt
 *
 * THE PILOT'S HEADLINE GATE.
 *
 * AAP 0.9.2 reproduces the user's requirement verbatim: "Facade behavior MUST be verified identical to
 * native Clojure calls for the same inputs (allow/deny parity) before the pilot is considered
 * complete." AAP 0.10.1 sets the threshold at 0 discrepancies. Nothing in this file is best-effort:
 * every one of the 342 cases below asserts an exact value against a live Clojure call, no case is
 * skipped, disabled or made conditional, and no tolerance is available anywhere.
 *
 * ## No user-specified rules govern this file
 *
 * `review_rules` reports, in a single line, that no rules were provided for this project; AAP 0.8 and
 * 0.11.2 record the same position. There is therefore no rule to name, cite or satisfy here, and none
 * is invented. What binds instead is the AAP itself plus enterprise-standard JUnit 5 practice -- and
 * the absence of rules is expressly not licence to lower the bar (AAP 0.8), least of all on a file
 * carrying a zero-tolerance gate.
 *
 * ## The one thing this file must never do
 *
 * AAP 0.2.4: "Delegate decisions, never replicate them." Not one expectation below is computed in
 * Kotlin. There is no literal `AccessResult` written as an expected value and no rejection message
 * written as an expected string: every assertion compares the facade's answer against the answer a
 * native Clojure call gave for the same row, under the same principal, on the same thread, in the same
 * fixture. An expectation computed here would be a second, drifting implementation of Metabase's
 * permission rules -- and `metabase.models.interface/can-read?` for a Card routes through
 * parent-collection inheritance, collection-id-only read models, dashboard-internal cards, tenant
 * scoping and sandboxing, so that second implementation would be a permission bug wearing a test's
 * clothes. The native call is the oracle; this file is a differential harness and nothing else.
 *
 * ## Two oracles per case, not one
 *
 * The AAP and this file's brief name `metabase.api.common/read-check` / `write-check` as the native
 * counterpart -- it is what `src/metabase/bookmarks/api.clj:54` actually calls, and what turns a
 * decision into the 404 or 403 a client sees. `test_bridge.clj`'s docstring argues instead for
 * `toucan2.core/select-one` followed by `can-read?` / `can-write?`, on the grounds that `read-check`
 * additionally logs and publishes `:event/read-permission-failure` on the deny path.
 *
 * Reading `src/metabase/api/common.clj:333-370` settles it without choosing: the two-argument arity of
 * `read-check` IS `(read-check (t2/select-one entity :id id))`, and its one-argument arity is
 * `(check-404 obj)` then `(check-403 (mi/can-read? obj))` with the event publish sitting inside a
 * `catch` that rethrows the very same exception. The two oracles are therefore identical by
 * construction, so consulting both is free -- and strictly stronger, because a divergence between them
 * stops being an unexamined assumption and becomes a failing assertion that names both answers.
 *
 * Each case consequently asserts twice: that the two native oracles agree with each other, and that
 * the facade agrees with them.
 *
 * ## The deny-path side effect is asserted, not assumed away
 *
 * That publish is no longer a difference between the facade and `read-check`: [BoundaryFacadeImpl]
 * reproduces it, and Region 12b compares the rows it produces against the rows the retained entry
 * point produces on the same fixture. Two consequences for the 342-case matrix, both stated so a
 * reader does not have to work them out:
 *
 *  * A denied case now publishes twice -- once from the facade, once from the entry-point oracle --
 *    and the ordering claim this section used to make still holds for the reason that matters. The only
 *    thing either publication does is append a `view_log` row, so neither can influence a permission
 *    decision, whichever order they run in.
 *  * The matrix runs with no premium features set, and `record-views!` short-circuits on
 *    `premium-features/log-enabled?` (`src/metabase/view_log/events/view_log.clj:109`), so the 342
 *    cases write no `view_log` row at all. Region 12b turns `:audit-app` on precisely because that is
 *    what makes the publication observable.
 *
 * ## Naming Clojure types here is correct, not a leak
 *
 * `backend/build.gradle.kts` declares this module exempt from the three AAP 0.2.4 seam checks, "being
 * their inside": `:verifySeamBytecode` and `:verifySeamStringLiterals` target `:bookmarks`, where a
 * `clojure.*` reference is forbidden outright. Here `clojure.lang.AFn`, `ExceptionInfo`, `IFn`,
 * `ILookup` and `Keyword` are the interop surface the harness is made of. What this file must NOT name
 * -- and does not -- is any Spring, Jakarta Servlet or Exposed type: none is on this module's
 * classpath (`backend/clojure-compat/build.gradle.kts` takes "no Spring, no servlet API, no Exposed"),
 * so naming one would not compile.
 *
 * ## Library constraints this file works within
 *
 * The module's only test dependency is `kotlin-test-junit5` 2.3.20, which resolves JUnit Jupiter
 * 5.10.1 with its engine and launcher and nothing else. There is no mocking framework -- and none is
 * wanted, since a differential test's whole point is to run against the real thing -- and no
 * `junit-jupiter-params`, so `@ParameterizedTest` and `@MethodSource` do not exist here. The 342 cases
 * are `DynamicTest`s produced by `@TestFactory`, nested in `DynamicContainer`s by group, target and
 * principal so the arithmetic AAP 0.10.2 requires (150 + 150 + 30 + 12 = 342) is readable straight off
 * the test report rather than inferred from a green tick.
 *
 * The root build sets `failOnNoDiscoveredTests = true`, which catches a class that discovers nothing
 * but not a factory that returns an empty stream, so every factory additionally checks its own size
 * against the expected count before returning -- and `matrixArithmetic` asserts every dimension, so a
 * silently dropped one fails loudly instead of shrinking the gate.
 *
 * ## What is deliberately NOT here
 *
 * OAuth scope, which `defendpoint` applies automatically to a scope-less endpoint, is enforced at the
 * request layer per matched operation and is asserted in `RingEntryPointTest` -- AAP 0.7.3 is explicit
 * that conflating the two would test the wrong layer, and `test_bridge.clj` deliberately supplies
 * nothing for it. Also absent: any `mt/user-http-request`-driven endpoint assertion (the differential
 * API suite's job), any of the 36 ported Clojure assertions (31 in `BookmarkControllerTest`, 3 in
 * `BookmarkCrossEndpointTest`, 2 in the normalizer and union-query tests -- zero belong here), the
 * connection-acquisition assertions of AAP 0.7.2, the golden-dataset SQL comparison, and anything
 * touching the shaded artifact or a Spring context.
 *
 * ## The test host is the build's job
 *
 * `backend/clojure-compat/build.gradle.kts` supplies the retained-Clojure classpath
 * (`clojure -A:dev:test:ee:ee-dev -Spath`), the JVM options verbatim from `deps.edn` in alias order,
 * the working directory (the Clojure project root -- `metabase.util.log` slurps a repository-relative
 * file during macroexpansion), and the `-Dmb.db.type` / `-Dmb.db.connection.uri` engine-matrix
 * pass-through. Nothing here constructs a classpath or reads, sets or restates a single JVM property:
 * doing so would put a second authority beside `deps.edn`, and timezone, encoding and locale are
 * exactly what the timestamp and error-body parity of AAP 0.10.2 measures.
 */

package metabase.compat

import clojure.lang.AFn
import clojure.lang.ExceptionInfo
import clojure.lang.IFn
import clojure.lang.ILookup
import clojure.lang.Keyword
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Differential fidelity harness for [BoundaryFacade]: 342 cases, each comparing the facade's answer
 * against a native Clojure call for the same inputs, plus the two [BoundaryFacade.currentUserId]
 * assertions and a self-check on the matrix arithmetic.
 *
 * ## The cross product (AAP 0.9.1.1)
 *
 * | Group                             | Cross product                          | Cases |
 * |-----------------------------------|----------------------------------------|-------|
 * | [checkReadParity]                 | 5 targets x 5 principals x 6 states    | 150   |
 * | [checkWriteParity]                | 5 targets x 5 principals x 6 states    | 150   |
 * | [checkReadApiKeyParity]           | 5 targets x 6 states, API-key caller   | 30    |
 * | [checkAllowedContentParity]       | 4 collection kinds x 3 implementations | 12    |
 * | **Total**                         |                                        | 342   |
 *
 * The API-key principal is read-only by construction: it cannot be a group manager, and the write
 * arity adds nothing to what the session legs already measure.
 *
 * ## Principals come from a probe, never from a reconstruction
 *
 * AAP 0.7.3 is the constraint that decides this design, and it fails silently rather than loudly when
 * it is got wrong. `*current-user-id*` in `metabase.api.common` is a dynamic Var bound per request by
 * `metabase.server.middleware.session`, and the permission machinery reads it indirectly. Rebuilding a
 * principal from a user id is provably lossy: `with-current-user-fetch-user-for-id`
 * (`src/metabase/request/session.clj:61-71`) selects five aliased columns and carries neither
 * `:is-group-manager?` nor `:permissions-set`, both of which `do-with-current-user` binds. A group
 * manager is one of the five matrix principals precisely because it is the case a reconstruction gets
 * wrong -- so these cases pass only because the probe composes the real middleware, and that is the
 * evidence the probe approach was necessary rather than merely tidy.
 *
 * `mt/user-http-request` cannot serve either: it drives an application endpoint and returns a
 * response, offering no point *inside* the bound scope at which a Kotlin comparison could run. The
 * probe is `test_bridge.clj`, which composes `wrap-session-key`, `wrap-current-user-info` and
 * `bind-current-user` around a callback and invokes it as the innermost handler on the calling thread.
 *
 * ## Isolation
 *
 * Every case builds its own fixture through `do-with-target-fixture`, which creates the **item** row
 * (never a bookmark row) inside `with-temp` -- hence inside a transaction that rolls back when the
 * callback returns, so no case can observe another's rows. The fixture is built OUTSIDE the principal
 * scope, as the bridge recommends: `*current-user-permissions-set*` is a delay realized once per
 * binding, so a grant made after something in the same principal scope has already dereferenced it
 * would be invisible. Building outside makes the grant's visibility independent of what the callback
 * does first.
 *
 * ## Anti-vacuity, which matters more here than anywhere else
 *
 * A 342-case differential matrix has one catastrophic failure mode: passing for the wrong reason. If a
 * fixture silently created nothing, 150 cases would compare `NotFound` against `NotFound` and report
 * green while proving nothing at all. Four structural guards close that off, and none of them predicts
 * a permission outcome:
 *
 *  * [assertFixtureShape] proves the target row is absent for the `target-absent` state and **present**
 *    for the other five, by selecting it directly;
 *  * [assertCollectionShape] proves a Library-typed fixture actually persisted its `:type`, without
 *    which the four enabled-enterprise content cases would degenerate into the no-op;
 *  * [assertContentAxisIsReal] proves the enterprise implementation is registered and the `:library`
 *    feature is in the state the axis claims, so no content axis can quietly become another;
 *  * [currentUserIdOnTheBoundThread] proves the native identity is non-null inside the probe, so the
 *    comparison cannot pass as `null == null`.
 *
 * ## Parallelism
 *
 * Sequential, deliberately. `do-with-target-fixture` reaches
 * `do-with-non-admin-groups-no-collection-perms` for four of the six states and archives a collection
 * for a fifth; both mutate global rows, and both assert the current test is not parallel. No
 * `junit-platform.properties` enables parallel execution in this build, and none should be added.
 */
@Suppress("LargeClass")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Interop Boundary fidelity: BoundaryFacade against native Clojure, 342 differential cases")
class BoundaryFacadeParityTest {
    // `LargeClass` is suppressed rather than fixed, and the reason is structural rather than a
    // preference. AAP 0.3.1, 0.4.1 and 0.5.1 fix this folder at exactly three files -- this class,
    // `RingEntryPointTest` and `ModuleClassLoaderTest` -- so the oracle, the bridge plumbing, the case
    // model and the factories have to be private members of this one class. The alternatives detekt is
    // pointing at (a `TestBase`, an `object TestFixtures`, a sub-package) are all a fourth file in a
    // folder the plan fixes at three, so the metric and the plan cannot both be satisfied and the plan
    // wins. Detekt runs with `ignoreFailures = true` in the root build, so this suppression changes no
    // gate; it records the decision where the next reader will look for it instead of leaving a warning
    // whose justification lives elsewhere. Every other detekt finding on this file has been fixed.

    /**
     * The subject. A real [BoundaryFacadeImpl] -- never a double.
     *
     * Its constructor is deliberately side-effect free (it resolves nothing until first use), so
     * constructing it here costs nothing and cannot depend on the harness being up yet. This is also
     * the single seam through which the negative control of AAP 0.10.3 is exercised during
     * development: wrapping this one value in a decorator that flips a single outcome is what proves
     * the matrix can fail, and it is removed again before commit.
     */
    private val facade: BoundaryFacade = BoundaryFacadeImpl()

    // =================================================================================================
    // Region 1a -- resolved Clojure handles
    // =================================================================================================
    //
    // Every var is resolved once, lazily, and cached. `ClojureRuntime` memoizes both the namespace load
    // and the var handle, so this is belt and braces -- but the matrix makes 342 * ~4 = well over a
    // thousand invocations, and paying a map lookup per invocation for no reason is the kind of detail
    // that turns a three-minute suite into a ten-minute one.
    //
    // `by lazy` rather than an eager `val`: class construction happens during JUnit's instantiation of
    // the test class, before `@BeforeAll` has brought the application database up. A var resolution
    // that early would load Metabase namespaces at an unpredictable point, and `ClojureRuntime.fn`
    // additionally asserts the var is bound -- a check that must run after the harness exists, not
    // before it.

    /** `metabase.api.common/read-check` -- the retained authorization entry point for the read arity. */
    private val readCheckFn: IFn by lazy { ClojureRuntime.fn(API_COMMON_NS, READ_CHECK_VAR) }

    /** `metabase.api.common/write-check` -- the same, for the write arity. */
    private val writeCheckFn: IFn by lazy { ClojureRuntime.fn(API_COMMON_NS, WRITE_CHECK_VAR) }

    /** `toucan2.core/select-one` -- existence, and the instance the permission multimethod dispatches on. */
    private val selectOneFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, SELECT_ONE_VAR) }

    /** `metabase.models.interface/can-read?`. Not re-exported from `metabase.permissions.core`. */
    private val canReadFn: IFn by lazy { ClojureRuntime.fn(MODEL_INTERFACE_NS, CAN_READ_VAR) }

    /** `metabase.models.interface/can-write?`. */
    private val canWriteFn: IFn by lazy { ClojureRuntime.fn(MODEL_INTERFACE_NS, CAN_WRITE_VAR) }

    /**
     * `metabase.collections.models.collection/check-allowed-content` -- the `defenterprise` dispatcher,
     * not either implementation. Resolving the dispatcher is the point: which implementation runs is
     * what the three content axes vary.
     */
    private val checkAllowedContentFn: IFn by lazy { ClojureRuntime.fn(COLLECTION_NS, CHECK_ALLOWED_CONTENT_VAR) }

    /**
     * `metabase.premium-features.token-check/has-feature?` -- used only to prove a content axis is the
     * axis it claims to be, never to decide an outcome.
     */
    private val hasFeatureFn: IFn by lazy { ClojureRuntime.fn(TOKEN_CHECK_NS, HAS_FEATURE_VAR) }

    /**
     * `metabase.test.initialize/initialize-if-needed!` -- variadic and internally guarded, so calling it
     * is idempotent. Liquibase creates the tables; nothing here creates a table by hand.
     */
    private val initializeIfNeededFn: IFn by lazy { ClojureRuntime.fn(TEST_INITIALIZE_NS, INITIALIZE_IF_NEEDED_VAR) }

    /**
     * `toucan2.core/count` -- how Region 12b observes the retained audit side effect.
     *
     * A count rather than a select, because what the assertions compare is a DELTA across one call and
     * nothing about the row's other columns. Counting also keeps the query to plain kv-args, with no
     * nested Clojure vector for an `:order-by`, which is the only reason to prefer it over `select`.
     */
    private val countFn: IFn by lazy { ClojureRuntime.fn(TOUCAN_NS, COUNT_VAR) }

    /**
     * `metabase.app-db.core/in-transaction?` -- the anti-vacuity guard for Region 12b.
     *
     * `metabase.batch-processing.impl/submit!` processes a batch synchronously when
     * `synchronous-batch-updates` is set OR when a transaction is already open
     * (`src/metabase/batch_processing/impl.clj:55-58`), and `do-with-target-fixture` builds every
     * fixture inside `with-temp`, hence inside a transaction. So the `view_log` insert the event
     * ultimately performs lands immediately and is rolled back with the fixture -- no setting is
     * temporarily written, and nothing is left behind.
     *
     * That is a property of the harness rather than of the code under test, which is exactly why
     * [assertBatchUpdatesAreSynchronous] asserts it instead of relying on it. Were a fixture to stop
     * opening a transaction, the insert would go to a 20-second grouper
     * (`src/metabase/view_log/events/view_log.clj:84,95-99`) and every assertion in the region would
     * observe zero rows and pass for the wrong reason -- which is not hypothetical: the `target-absent`
     * state opens no transaction, and [withSynchronousBatchUpdates] is why that case is still sound.
     */
    private val inTransactionFn: IFn by lazy { ClojureRuntime.fn(APP_DB_CORE_NS, IN_TRANSACTION_VAR) }

    /**
     * `metabase.batch-processing.settings/synchronous-batch-updates` and its generated `!` setter.
     *
     * The second half of `submit!`'s disjunction, and the half Region 12b has to supply itself. Four of
     * its five audit cases run inside a fixture transaction, but `do-with-target-fixture` short-circuits
     * the `target-absent` state -- it computes one-past-the-maximum id and calls the callback directly
     * (`test_bridge.clj:886-887`), with no `with-temp` and so no transaction. That case is the one where
     * the assertion is that NO row appears, which is precisely where asynchronous queueing would produce
     * a false pass: a wrongly published event would sit in the grouper and the delta would read zero.
     * Setting the flag makes the precondition uniform across all five instead of an accident of which
     * fixture state was chosen.
     *
     * `defsetting` generates the `!` setter from the same name
     * (`src/metabase/settings/models/setting.clj:1441`); the setting exists for exactly this purpose and
     * says so in its own docstring, "Should be used for testing purposes only"
     * (`src/metabase/batch_processing/settings.clj:8`).
     */
    private val synchronousBatchUpdatesFn: IFn by lazy {
        ClojureRuntime.fn(BATCH_SETTINGS_NS, SYNCHRONOUS_BATCH_UPDATES_VAR)
    }
    private val setSynchronousBatchUpdatesFn: IFn by lazy {
        ClojureRuntime.fn(BATCH_SETTINGS_NS, "$SYNCHRONOUS_BATCH_UPDATES_VAR!")
    }

    /**
     * `metabase.premium-features.test-util/do-with-premium-features` -- already a plain
     * `[features thunk]`, which is why `test_bridge.clj` deliberately adds no wrapper for it.
     */
    private val doWithPremiumFeaturesFn: IFn by lazy {
        ClojureRuntime.fn(PREMIUM_TEST_UTIL_NS, DO_WITH_PREMIUM_FEATURES_VAR)
    }

    // The `defenterprise` registry surgery of [withEnterpriseImplementationUnregistered] needs five
    // ordinary `clojure.core` functions. `swap!` with `update` is used rather than `reset!` over the
    // whole map so that a concurrent lazy enterprise registration elsewhere in the JVM cannot be
    // clobbered by the restore.

    private val derefFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "deref") }
    private val swapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "swap!") }
    private val updateFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "update") }
    private val assocFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "assoc") }
    private val dissocFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NS, "dissoc") }

    // The eight-name frozen surface of `test_bridge.clj`. Three of those eight --
    // `do-with-root-collection-perms-blocked`, `do-with-model-cleanup` and `archive-collection!` -- are
    // deliberately NOT resolved here. `do-with-target-fixture` applies the first for the four states
    // its `states-starting-from-no-collection-perms` set names, and the third for
    // `parent-collection-archived`; restating either would duplicate fixture logic that can then
    // diverge from the bridge's own table. Nothing in this matrix creates a row outside `with-temp`, so
    // there is nothing for `do-with-model-cleanup` to clean up. Resolving a var this file never invokes
    // would be an unused handle, and an unused handle in a harness is a claim about the contract that
    // nothing checks.

    private val bridgeSessionPrincipalFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, "do-with-session-principal") }
    private val bridgeApiKeyPrincipalFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, "do-with-api-key-principal") }
    private val bridgeGroupManagerPrincipalFn: IFn by lazy {
        ClojureRuntime.fn(BRIDGE_NS, "do-with-group-manager-principal")
    }
    private val bridgeNilPrincipalFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, "do-with-nil-principal") }
    private val bridgeTargetFixtureFn: IFn by lazy { ClojureRuntime.fn(BRIDGE_NS, "do-with-target-fixture") }

    // =================================================================================================
    // Region 1b -- interned keywords and symbols
    // =================================================================================================

    /** `:id`, for the `select-one` condition. */
    private val idKeyword: Any by lazy { ClojureRuntime.keyword(null, "id") }

    /** `:type`, for reading a collection's persisted Library type back out of the row. */
    private val typeKeyword: Any by lazy { ClojureRuntime.keyword(null, "type") }

    /** `:status-code`, the only key `ex-data` carries on the paths this file translates. */
    private val statusCodeKeyword: Any by lazy { ClojureRuntime.keyword(null, "status-code") }

    /** `:oss` and `:ee`, the two registry slots `defenterprise` dispatches between. */
    private val ossKeyword: Any by lazy { ClojureRuntime.keyword(null, "oss") }
    private val eeKeyword: Any by lazy { ClojureRuntime.keyword(null, "ee") }

    /**
     * `:model/ViewLog` and the two `view_log` columns Region 12b counts on.
     *
     * The column keywords are snake_case because they are columns, not event keys: `generate-view`
     * emits `:user_id` and `:has_access` (`src/metabase/view_log/events/view_log.clj:119-124`), while
     * the event map the facade publishes uses the kebab-case `:user-id` / `:has-access`. Conflating
     * the two would silently count nothing.
     */
    private val viewLogModelKeyword: Any by lazy { ClojureRuntime.keyword(MODEL_KEYWORD_NS, VIEW_LOG_MODEL_NAME) }
    private val userIdColumnKeyword: Any by lazy { ClojureRuntime.keyword(null, "user_id") }
    private val hasAccessColumnKeyword: Any by lazy { ClojureRuntime.keyword(null, "has_access") }

    /** `:library`, the premium feature the enterprise content validation is gated on. */
    private val libraryFeatureKeyword: Any by lazy { ClojureRuntime.keyword(null, LIBRARY_FEATURE_NAME) }

    /**
     * `:model/CollectionBookmark` -- the fixed content type the bookmarks call site passes
     * (`src/metabase/bookmarks/models/bookmark.clj:189-195`), which is why
     * [BoundaryFacade.checkAllowedContent] takes a collection id alone and supplies this internally.
     * The oracle has to pass it explicitly, because it calls the two-argument retained function.
     */
    private val collectionBookmarkKeyword: Any by lazy {
        ClojureRuntime.keyword(MODEL_KEYWORD_NS, "CollectionBookmark")
    }

    /**
     * The `defenterprise` registry key for the content check: the symbol
     * `metabase-enterprise.library.validation/check-allowed-content`.
     *
     * `defenterprise-impl` builds it as `(symbol (str ee-ns "/" fn-name))`
     * (`src/metabase/premium_features/defenterprise.clj:99`), and symbol equality is by namespace and
     * name, so interning the two segments separately produces the same key.
     */
    private val checkAllowedContentRegistryKey: Any by lazy {
        ClojureRuntime.symbol(LIBRARY_VALIDATION_NS, CHECK_ALLOWED_CONTENT_VAR)
    }

    /** The `defenterprise` registry atom itself -- the var holds it, so this is a deref of the var. */
    private val registryAtom: Any by lazy {
        ClojureRuntime.deref(DEFENTERPRISE_NS, REGISTRY_VAR)
            ?: error(
                "The Clojure var $DEFENTERPRISE_NS/$REGISTRY_VAR holds nil rather than the defenterprise " +
                    "registry atom. That registry is how the OSS/enterprise dispatch of " +
                    "$CHECK_ALLOWED_CONTENT_VAR is decided, so the three content-validation axes cannot " +
                    "be distinguished without it.",
            )
    }

    /**
     * `:model/Card`, `:model/Dashboard`, `:model/Collection`, `:model/Document`, `:model/Exploration` --
     * the **item** models, keyed by [TargetKind].
     *
     * This mapping is restated here on purpose, and it is the one restatement in the file that is
     * correct. A differential test may not ask its subject what it thinks the answer is: taking the
     * model keywords from [BoundaryFacadeImpl] would compare the facade against itself, and the
     * negative control of AAP 0.10.3 -- point one target at its *bookmark* model and confirm the matrix
     * fails -- is only meaningful because this table is the harness's own.
     *
     * They are the first element of each entry in the private `lookup` map at
     * `src/metabase/bookmarks/api.clj:25-31`, which is exactly what the retained create path
     * read-checks at `:54`. Using `:model/CardBookmark` instead would dispatch `can-read?` on a row
     * scoped by `user_id` whose owner can always read it, authorizing the caller against their own
     * bookmark rather than against the item it points at -- an invalid matrix that would still be
     * green.
     */
    private val itemModelKeywords: Map<TargetKind, Any> by lazy {
        TargetKind.entries.associateWith { target ->
            ClojureRuntime.keyword(MODEL_KEYWORD_NS, itemModelName(target))
        }
    }

    /** The simple name of the item model for [target]; see [itemModelKeywords] for why it lives here. */
    private fun itemModelName(target: TargetKind): String = when (target) {
        TargetKind.CARD -> "Card"
        TargetKind.DASHBOARD -> "Dashboard"
        TargetKind.COLLECTION -> "Collection"
        TargetKind.DOCUMENT -> "Document"
        TargetKind.EXPLORATION -> "Exploration"
    }

    // =================================================================================================
    // Region 2 -- the callback adapter: how a Kotlin body runs inside a Clojure scope
    // =================================================================================================
    //
    // Every wrapper in `test_bridge.clj` takes a callback as its LAST argument and returns the
    // callback's value. Kotlin can only hand Clojure an `IFn`, so each body is passed as a hand-written
    // `AFn` overriding the arity the wrapper invokes. Exceptions are not caught anywhere in this region:
    // the bridge documents that it swallows nothing, so an assertion failure propagates out through the
    // middlewares' `binding` frames -- which unwind correctly -- and reaches JUnit with its stack
    // intact, while every wrapped macro's own `finally` still runs.

    /**
     * A one-slot box around a callback's result.
     *
     * The indirection earns its keep: without it, a wrapper that returned `nil` and a wrapper that
     * never invoked the callback at all would be indistinguishable, and the second is a real failure
     * mode. `do-with-session-principal` retries once when the middleware resolves no principal and
     * throws on a second failure precisely so the callback is never silently skipped -- but that is the
     * bridge's promise, and a harness asserting zero discrepancies should verify its own scaffolding
     * rather than trust it. A non-null [Boxed] coming back is the proof the body ran.
     */
    private class Boxed<out T>(val value: T)

    /** Adapts a zero-argument Kotlin body to the `IFn` the bridge's principal wrappers invoke. */
    private class Thunk<out T>(private val body: () -> T) : AFn() {
        override fun invoke(): Any = Boxed(body())
    }

    /**
     * Adapts a one-argument Kotlin body to the `IFn` `do-with-target-fixture` invokes.
     *
     * That wrapper alone calls its callback with an argument -- the fixture context map -- so it alone
     * needs this arity. Passing a [Thunk] there would fail with an `ArityException` from `AFn`, which
     * is a loud failure rather than a silent one, but the right arity is better than a good error
     * message.
     */
    private class Thunk1<out T>(private val body: (Any?) -> T) : AFn() {
        override fun invoke(argument: Any?): Any = Boxed(body(argument))
    }

    /**
     * Unwraps what a bridge wrapper returned, failing loudly if it is not a [Boxed].
     *
     * A non-[Boxed] return means one of two things, both of which invalidate every case that ran
     * through that wrapper: the body was never invoked, or the wrapper stopped returning the callback's
     * value. Either is a broken contract with `test_bridge.clj`, and both must fail rather than yield a
     * plausible-looking `null`.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> unbox(returned: Any?, wrapper: String): T {
        val boxed = returned as? Boxed<T>
            ?: fail(
                "`$BRIDGE_NS/$wrapper` returned ${describe(returned)} instead of the callback's boxed " +
                    "value. Its frozen contract is that it invokes the callback exactly once and returns " +
                    "whatever the callback returned, so either the callback never ran -- in which case " +
                    "every case routed through this wrapper asserted nothing -- or the wrapper's return " +
                    "value changed.",
            )
        return boxed.value
    }

    /** A short, safe description of an unexpected value, for failure messages. */
    private fun describe(value: Any?): String =
        if (value == null) "nil" else "a ${value.javaClass.name} (${value.toString().take(MAX_DESCRIBED_LENGTH)})"

    /**
     * The readable name of an [AccessResult].
     *
     * [AccessResult]'s three implementations are `object`s that deliberately override nothing --
     * `AccessResult.kt` records the type as frozen, with "no fourth member, no payload on any member, no
     * `isAllowed` convenience property and no `toHttpStatus()` helper" -- so their `toString` is
     * `Object`'s, and interpolating one yields `metabase.compat.AccessResult$NotFound@70a3ca17`. That is
     * unreadable in a CI log and, worse, indistinguishable at a glance from `AccessResult$Denied@...`,
     * which is exactly the distinction a failure here is usually about. Rendering is therefore done
     * here, in the harness, rather than by widening a frozen SPI type for a test's convenience.
     *
     * The `when` is exhaustive over the sealed interface with no `else`, so a fourth member would be a
     * compile error rather than a silent `null` in a message.
     */
    private fun render(result: AccessResult): String = when (result) {
        AccessResult.NotFound -> "NotFound (caller returns 404)"
        AccessResult.Denied -> "Denied (caller returns 403)"
        AccessResult.Allowed -> "Allowed"
    }

    /** The readable name of a [ContentCheck]; [ContentCheck.Ok] has the same `toString` problem. */
    private fun render(result: ContentCheck): String = when (result) {
        ContentCheck.Ok -> "Ok"
        is ContentCheck.Rejected -> "Rejected(\"${result.message}\")"
    }

    // =================================================================================================
    // Region 3 -- bridge plumbing: principals, fixtures and the three content axes
    // =================================================================================================

    /** Runs [body] with [user] as the acting principal, established by the real session middleware. */
    private fun <T> withSessionPrincipal(user: String, body: () -> T): T =
        unbox(bridgeSessionPrincipalFn.invoke(user, Thunk(body)), "do-with-session-principal")

    /**
     * Runs [body] under [principal].
     *
     * The five matrix principals plus the API-key caller, each delegated to the bridge probe that
     * composes the real middleware for it. Nothing here builds a `current-user-info` map, fetches a
     * user by id, or rebinds a dynamic var: AAP 0.7.3 permits exactly one use of
     * `metabase.request.session/do-with-current-user` in this pilot, it is for the `nil` principal, and
     * it lives inside the bridge rather than here.
     */
    private fun <T> withPrincipal(principal: Principal, body: () -> T): T = when (principal) {
        Principal.RASTA -> withSessionPrincipal(TEST_USER_RASTA, body)
        Principal.CROWBERTO -> withSessionPrincipal(TEST_USER_CROWBERTO, body)
        Principal.NO_ACCESS -> withSessionPrincipal(TEST_USER_LUCKY, body)
        Principal.UNAUTHENTICATED ->
            unbox(bridgeNilPrincipalFn.invoke(Thunk(body)), "do-with-nil-principal")
        Principal.GROUP_MANAGER ->
            unbox(bridgeGroupManagerPrincipalFn.invoke(Thunk(body)), "do-with-group-manager-principal")
        Principal.API_KEY ->
            unbox(bridgeApiKeyPrincipalFn.invoke(Thunk(body)), "do-with-api-key-principal")
    }

    /**
     * Builds the fixture for one matrix cell and runs [body] with its context.
     *
     * [state] is passed as the Kotlin enum constant name. That is not a convenience the bridge
     * tolerates but a documented part of its coercion contract: `->keyword` lower-cases and maps `_` to
     * `-`, so `PRESENT_NO_PERMISSIONS` and `present-no-permissions` land on the same keyword. Passing
     * the name removes a duplicated string table -- and an unknown state throws with the list of valid
     * values, so a typo fails loudly instead of quietly building the wrong fixture.
     *
     * The same holds for [target]: `CARD` lower-cases to `"card"`.
     */
    private fun <T> withTargetFixture(target: TargetKind, state: String, body: (Fixture) -> T): T {
        val callback = Thunk1 { context -> body(Fixture(context, target, state)) }
        return unbox(bridgeTargetFixtureFn.invoke(target.name, state, callback), "do-with-target-fixture")
    }

    /**
     * Typed view over the context map `do-with-target-fixture` hands its callback.
     *
     * The map is a Clojure map with String keys, which makes it a `java.util.Map` and an [ILookup]. The
     * latter is used because it is what the value actually is, so a wrong type produces a message that
     * names the contract rather than a `ClassCastException` from inside a generic accessor.
     *
     * Ids arrive as whatever the application database returns for an integer primary key -- `Integer`
     * on one engine, `Long` on another -- so every read goes through `Number` rather than casting.
     * Getting that wrong would fail on exactly one of the three engines, which is the least useful
     * place for a test harness to be fragile.
     */
    private inner class Fixture(context: Any?, val target: TargetKind, val requestedState: String) {

        private val lookup: ILookup = context as? ILookup
            ?: fail(
                "`$BRIDGE_NS/do-with-target-fixture` handed its callback ${describe(context)} instead of " +
                    "the documented context map for $target/$requestedState.",
            )

        /** The id to pass to [BoundaryFacade.checkRead] / [BoundaryFacade.checkWrite]. */
        val targetId: Long
            get() = (lookup.valAt(FIXTURE_KEY_TARGET_ID) as? Number)?.toLong()
                ?: fail(
                    "The fixture context for $target/$requestedState carries no numeric " +
                        "\"$FIXTURE_KEY_TARGET_ID\"; every state, `target-absent` included, supplies one.",
                )

        /**
         * The governing collection's id -- the item's container, or the target itself for a collection
         * target -- or `null` when the target sits in the Root Collection or nothing was created.
         */
        val collectionId: Long? get() = (lookup.valAt(FIXTURE_KEY_COLLECTION_ID) as? Number)?.toLong()

        /** The Library `:type` the fixture reports having set, normalized to a plain name. */
        val reportedCollectionType: String? get() = clojureName(lookup.valAt(FIXTURE_KEY_COLLECTION_TYPE))
    }

    /**
     * Runs [body] with the premium token features set to [features].
     *
     * `do-with-premium-features` is already a plain `[features thunk]`, which is why the bridge adds no
     * wrapper for it and why this file calls it directly. It coerces its argument with
     * `(set (map name features))`, so a `java.util.List` of Strings is exactly what it wants and an
     * empty list means "no premium features at all".
     */
    private fun <T> withPremiumFeatures(features: List<String>, body: () -> T): T =
        unbox(doWithPremiumFeaturesFn.invoke(features, Thunk(body)), DO_WITH_PREMIUM_FEATURES_VAR)

    /**
     * Runs [body] under [axis], the third dimension of the content-validation cases.
     *
     * Three axes, and the third one needs explaining because it is driven differently from the other
     * two -- which this file's brief asks be recorded precisely rather than glossed.
     *
     * `check-allowed-content` is a `defenterprise`, so which implementation runs is decided at call
     * time by `dynamic-ee-oss-fn` (`src/metabase/premium_features/defenterprise.clj:43-60`), which
     * reads the registry on **every** invocation and picks `:ee` when the feature check passes, a
     * `:fallback` if one is a function, and `:oss` otherwise. So:
     *
     *  * [ContentAxis.ENTERPRISE_FEATURE_ENABLED] -- feature on, `:ee` registered: the enterprise
     *    implementation runs. These four cases are the whole gate; the other eight yield `Ok` for every
     *    collection, so an implementation that always answered `Ok` would still pass two thirds of the
     *    group.
     *  * [ContentAxis.ENTERPRISE_FEATURE_DISABLED] -- feature off: `defenterprise` falls back to the
     *    OSS no-op. Driven by the feature flag alone.
     *  * [ContentAxis.OSS_NO_OP] -- an OSS build, where the enterprise namespace is not on the
     *    classpath at all. There is no premium-feature flag for that, because it is not a licensing
     *    state: it is the absence of code. It is reproduced by temporarily removing the `:ee` slot from
     *    the registry entry, with the feature left ON -- so the OSS path is reached because the
     *    enterprise implementation is *absent*, which is a genuinely different branch of the dispatcher
     *    from the feature-off case, and not merely a second way to switch the feature off.
     *
     * Removing the slot is what makes the axis real for BOTH sides of the comparison. Invoking the
     * registry's `:oss` function directly would move only the oracle, leaving the facade on whichever
     * implementation the dispatcher still resolved -- which would compare two different code paths and
     * call the result parity.
     */
    private fun <T> withContentAxis(axis: ContentAxis, body: () -> T): T = when (axis) {
        ContentAxis.ENTERPRISE_FEATURE_ENABLED -> withPremiumFeatures(listOf(LIBRARY_FEATURE_NAME)) {
            assertContentAxisIsReal(axis)
            body()
        }

        ContentAxis.ENTERPRISE_FEATURE_DISABLED -> withPremiumFeatures(emptyList()) {
            assertContentAxisIsReal(axis)
            body()
        }

        ContentAxis.OSS_NO_OP -> withPremiumFeatures(listOf(LIBRARY_FEATURE_NAME)) {
            val result = withEnterpriseImplementationUnregistered {
                assertContentAxisIsReal(axis)
                body()
            }
            // Verified here rather than inside the `finally` below: a check in a `finally` that fails
            // would replace the real failure with its own, and a registry left un-restored would then
            // silently change the meaning of every later case in this class.
            assertNotNull(
                registeredEnterpriseImplementation(),
                "The `$eeKeyword` slot of the $DEFENTERPRISE_NS registry entry for " +
                    "$checkAllowedContentRegistryKey was not restored after the OSS axis. Every " +
                    "subsequent enterprise case in this class would silently run the OSS no-op.",
            )
            result
        }
    }

    /**
     * Runs [body] with the enterprise `check-allowed-content` implementation temporarily unregistered,
     * restoring it afterwards whatever happens.
     *
     * `swap!` with `update` on the single registry key, rather than `reset!` over the whole map: another
     * `defenterprise` namespace may register itself lazily on any thread while this runs, and restoring
     * a whole snapshot would erase it.
     */
    private fun <T> withEnterpriseImplementationUnregistered(body: () -> T): T {
        val implementation = registeredEnterpriseImplementation()
            ?: fail(
                "The $DEFENTERPRISE_NS registry entry for $checkAllowedContentRegistryKey has no " +
                    "`$eeKeyword` slot to remove, so the enterprise implementation is not loaded and the " +
                    "OSS axis cannot be distinguished from the enterprise ones. `@BeforeAll` forces that " +
                    "registration, so reaching this point means it did not take effect.",
            )
        swapFn.invoke(registryAtom, updateFn, checkAllowedContentRegistryKey, dissocFn, eeKeyword)
        return try {
            assertNull(
                registeredEnterpriseImplementation(),
                "Removing the `$eeKeyword` slot from the $DEFENTERPRISE_NS registry entry for " +
                    "$checkAllowedContentRegistryKey did not take effect, so this case would run the " +
                    "enterprise implementation while claiming to run the OSS no-op.",
            )
            body()
        } finally {
            swapFn.invoke(registryAtom, updateFn, checkAllowedContentRegistryKey, assocFn, eeKeyword, implementation)
        }
    }

    /** The registry entry for `check-allowed-content`, or `null` if nothing is registered under it. */
    private fun registryEntry(): ILookup? {
        val registry = derefFn.invoke(registryAtom) as? ILookup
            ?: fail(
                "Dereferencing the $DEFENTERPRISE_NS/$REGISTRY_VAR atom produced " +
                    "${describe(derefFn.invoke(registryAtom))} rather than a Clojure map.",
            )
        return registry.valAt(checkAllowedContentRegistryKey) as? ILookup
    }

    /** The registered enterprise implementation of `check-allowed-content`, or `null` if there is none. */
    private fun registeredEnterpriseImplementation(): Any? = registryEntry()?.valAt(eeKeyword)

    /** Whether the `:library` premium feature is currently enabled, per the retained token check. */
    private fun libraryFeatureEnabled(): Boolean = clojureTruthy(hasFeatureFn.invoke(libraryFeatureKeyword))

    /**
     * Proves [axis] is the axis it claims to be, before any comparison is made under it.
     *
     * Without this, the most damaging failure in the group is invisible: if the enterprise namespace
     * were not loaded, [ContentAxis.ENTERPRISE_FEATURE_ENABLED] would quietly become a third copy of
     * the no-op, all twelve cases would return `Ok`, the facade would agree, and the report would be
     * green having tested nothing but the happy path. None of this predicts an outcome -- it asserts
     * which implementation the dispatcher is about to reach.
     */
    private fun assertContentAxisIsReal(axis: ContentAxis) {
        val entry = registryEntry()
            ?: fail(
                "The $DEFENTERPRISE_NS registry has no entry for $checkAllowedContentRegistryKey, so " +
                    "`$COLLECTION_NS/$CHECK_ALLOWED_CONTENT_VAR` would dispatch to nothing.",
            )
        assertNotNull(
            entry.valAt(ossKeyword),
            "The $DEFENTERPRISE_NS registry entry for $checkAllowedContentRegistryKey has no " +
                "`$ossKeyword` slot; every axis depends on the OSS implementation being present.",
        )
        assertEquals(
            axis.expectsEnterpriseImplementation,
            registeredEnterpriseImplementation() != null,
            "Axis ${axis.label} requires the `$eeKeyword` registry slot to be " +
                "${if (axis.expectsEnterpriseImplementation) "present" else "absent"}, and it is not. " +
                "The axis would silently become a different one.",
        )
        assertEquals(
            axis.expectsLibraryFeature,
            libraryFeatureEnabled(),
            "Axis ${axis.label} requires the `$libraryFeatureKeyword` premium feature to be " +
                "${if (axis.expectsLibraryFeature) "enabled" else "disabled"}, and it is not.",
        )
    }

    // =================================================================================================
    // Region 4 -- the native oracles
    // =================================================================================================
    //
    // Two independent native routes to the same decision, and one to the content verdict. Every
    // expectation in this file comes from here; nothing below computes a permission answer.

    /**
     * The decision the retained authorization ENTRY POINT gives: `metabase.api.common/read-check` or
     * `write-check`, called with the item model and the id exactly as
     * `src/metabase/bookmarks/api.clj:54` does.
     *
     * The mapping is read straight out of `src/metabase/api/common.clj`: the two-argument arity is
     * `(read-check (t2/select-one entity :id id))` (`:349-350`), the one-argument arity runs
     * `(check-404 obj)` and then `(check-403 (mi/can-read? obj))` (`:337-339`), `check-404` throws with
     * `generic-404` (`:264-272`) and `check-403` with `generic-403` (`:281-288`), and `check-one`
     * assembles both as `(ex-info (str message) (assoc info :status-code code))` (`:142-150`). So every
     * status arrives in `ex-data` under `:status-code`, and there are exactly three outcomes:
     * **404 -> [AccessResult.NotFound], 403 -> [AccessResult.Denied], no throw -> [AccessResult.Allowed]**.
     *
     * Any other status is a genuine surprise -- the retained code has no fourth branch on this path --
     * so it is raised rather than folded into one of the three, which would manufacture agreement.
     *
     * Side effects are deliberately not asserted on. The deny path also logs and publishes
     * `:event/read-permission-failure` before rethrowing (`:339-346`); the facade does neither, by
     * design, and the gate is about the decision.
     */
    private fun nativeDecisionViaEntryPoint(arity: Arity, target: TargetKind, id: Long): AccessResult {
        val entryPoint = when (arity) {
            Arity.READ -> readCheckFn
            Arity.WRITE -> writeCheckFn
        }
        return try {
            entryPoint.invoke(itemModelKeywords.getValue(target), id)
            AccessResult.Allowed
        } catch (thrown: ExceptionInfo) {
            when (val status = statusCodeOf(thrown)) {
                HTTP_NOT_FOUND -> AccessResult.NotFound
                HTTP_FORBIDDEN -> AccessResult.Denied
                else -> throw AssertionError(
                    "`$API_COMMON_NS/${arity.entryPointVar}` threw status $status for " +
                        "${itemModelName(target)} $id. That path produces only 404 (absent) and 403 " +
                        "(denied), so this is neither an allow nor a deny and must not be mapped onto " +
                        "one: message=${thrown.message}, ex-data=${thrown.data}.",
                    thrown,
                )
            }
        }
    }

    /**
     * The same decision reached through the entry point's CONSTITUENTS: `toucan2.core/select-one` on the
     * item model, then `metabase.models.interface/can-read?` / `can-write?` on the instance it returned.
     *
     * This is the route `test_bridge.clj` names as the facade's native counterpart, and it is what
     * [BoundaryFacadeImpl] performs. Asserting it alongside [nativeDecisionViaEntryPoint] costs one
     * extra query and buys the guarantee that the facade's decomposition of `read-check` into
     * "select, then dispatch" is itself faithful -- the step where a plausible-looking implementation
     * could use the `[model pk]` arity of `can-read?` and collapse absent and denied into one `false`.
     *
     * Clojure truthiness, not Kotlin nullability, decides both branches: `check-404` fires on `nil`
     * **or** `false`, and a permission predicate may legitimately answer `false`.
     */
    private fun nativeDecisionViaConstituents(arity: Arity, target: TargetKind, id: Long): AccessResult {
        val instance = selectOneFn.invoke(itemModelKeywords.getValue(target), idKeyword, id)
        if (!clojureTruthy(instance)) {
            return AccessResult.NotFound
        }
        val permission = when (arity) {
            Arity.READ -> canReadFn
            Arity.WRITE -> canWriteFn
        }
        return if (clojureTruthy(permission.invoke(instance))) AccessResult.Allowed else AccessResult.Denied
    }

    /**
     * The native content verdict: `metabase.collections.models.collection/check-allowed-content` invoked
     * with the fixed `:model/CollectionBookmark` content type and [collectionId].
     *
     * The translation is the contract that must not be approximated. The enterprise implementation
     * throws `(ex-info error-message {:status-code 400})`
     * (`enterprise/backend/src/metabase_enterprise/library/validation.clj:33`), so **the
     * human-readable text is the exception's message and `ex-data` carries only `:status-code`**. The
     * text is therefore read with `ex-message` and never looked for in `ex-data`, where it does not
     * exist -- a facade that looked there would produce a `Rejected` with no text and, downstream, a
     * 400 with an empty body.
     *
     * The message is propagated, never matched. Four strings are reachable in that namespace and not one
     * of them appears in this file as an expected value: comparing against a known set would make a
     * wording change on the retained side a test failure instead of a non-event, and would let a facade
     * that hard-coded the same set pass while agreeing with nothing.
     */
    private fun nativeContentCheck(collectionId: Long): ContentCheck =
        try {
            checkAllowedContentFn.invoke(collectionBookmarkKeyword, collectionId)
            ContentCheck.Ok
        } catch (thrown: ExceptionInfo) {
            val status = statusCodeOf(thrown)
            val message = thrown.message
            if (status != HTTP_BAD_REQUEST || message == null) {
                throw AssertionError(
                    "`$COLLECTION_NS/$CHECK_ALLOWED_CONTENT_VAR` threw status $status with message " +
                        "${describe(message)} for collection $collectionId. The content-validation path " +
                        "throws only status $HTTP_BAD_REQUEST with a message, so this is not a content " +
                        "rejection and must not be reported as one: ex-data=${thrown.data}.",
                    thrown,
                )
            }
            ContentCheck.Rejected(message)
        }

    /**
     * The native identity: a deref of `*current-user-id*` in `metabase.api.common`, on the calling thread.
     *
     * `(def ^:dynamic ^Integer *current-user-id* ... nil)` (`src/metabase/api/common.clj:104-106`), and
     * `Var.deref()` returns the thread binding when there is one and the `nil` root otherwise -- which
     * is precisely the distinction the two [BoundaryFacade.currentUserId] assertions turn on.
     *
     * A non-nil, non-numeric value is raised rather than silently coerced to `null`: that would make the
     * off-thread assertion pass for the wrong reason.
     */
    private fun nativeCurrentUserId(): Int? =
        when (val bound = ClojureRuntime.deref(API_COMMON_NS, CURRENT_USER_ID_VAR)) {
            null -> null
            is Number -> bound.toInt()
            else -> fail(
                "`$API_COMMON_NS/$CURRENT_USER_ID_VAR` holds ${describe(bound)}, which is neither nil nor " +
                    "a number. The session middleware binds an Integer user id or leaves the nil root in " +
                    "place, so the harness cannot read an identity to compare against.",
            )
        }

    /** The `:status-code` from an `ex-data` map, read through `Number` because Clojure reads `400` as a `Long`. */
    private fun statusCodeOf(thrown: ExceptionInfo): Int? =
        (thrown.data?.valAt(statusCodeKeyword) as? Number)?.toInt()

    /** Clojure truthiness: only `nil` and `false` are falsey. */
    private fun clojureTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        else -> true
    }

    /**
     * The plain name of a Clojure keyword or string, or `null`.
     *
     * A collection's `:type` is a `varchar` with no Toucan transform (`deftransforms` for
     * `:model/Collection` covers `:namespace` and `:authority_level` only,
     * `src/metabase/collections/models/collection.clj:279-281`), so it reads back as a String today.
     * Normalizing anyway costs one branch and means a future transform would not turn
     * [assertCollectionShape] into a false failure about a difference that is purely a representation.
     */
    private fun clojureName(value: Any?): String? = when (value) {
        null -> null
        is Keyword -> value.name
        else -> value.toString()
    }

    // =================================================================================================
    // Region 5 -- the facade under test, with the seam guarded
    // =================================================================================================

    /**
     * Calls the facade arity [Arity] under test, failing if a Clojure exception escapes it.
     *
     * AAP 0.9.1.1 requires that "no untyped Clojure exception ever crosses into a module that
     * deliberately has no Clojure types". A `clojure.lang.ExceptionInfo` reaching `backend/bookmarks`
     * would be exactly that, and it would arrive as an unhandled 500 rather than the 404 or 403 the
     * frozen contract promises -- so it is a failure of this gate and not merely an error in it.
     *
     * The message stops short of blaming the facade outright: if the native call throws the same thing,
     * the finding is about the retained path and the oracles below will say so. Either way it is a
     * finding, and either way it fails.
     */
    private fun facadeDecision(arity: Arity, target: TargetKind, id: Long, case: PermissionCase): AccessResult =
        try {
            when (arity) {
                Arity.READ -> facade.checkRead(target, id)
                Arity.WRITE -> facade.checkWrite(target, id)
            }
        } catch (leaked: ExceptionInfo) {
            throw AssertionError(
                "BoundaryFacade.${arity.facadeMethod} let a clojure.lang.ExceptionInfo escape for " +
                    "${case.displayName} (id=$id): no untyped Clojure exception may cross the seam, and a " +
                    "throw here surfaces as a 500 where the frozen contract promises a status. " +
                    "status=${statusCodeOf(leaked)}, message=${leaked.message}. If the native call throws " +
                    "the same exception the finding is on the retained path, but it is still a finding.",
                leaked,
            )
        }

    /** Calls [BoundaryFacade.checkAllowedContent], failing if a Clojure exception escapes it. */
    private fun facadeContentCheck(collectionId: Long, case: ContentCase): ContentCheck =
        try {
            facade.checkAllowedContent(collectionId)
        } catch (leaked: ExceptionInfo) {
            throw AssertionError(
                "BoundaryFacade.checkAllowedContent let a clojure.lang.ExceptionInfo escape for " +
                    "${case.displayName} (collection=$collectionId). Translating that throw into a " +
                    "ContentCheck is the entire purpose of the operation, so letting it through is the " +
                    "one failure this case exists to catch. status=${statusCodeOf(leaked)}, " +
                    "message=${leaked.message}.",
                leaked,
            )
        }

    // =================================================================================================
    // Region 6 -- anti-vacuity: proving each fixture is the fixture the case needs
    // =================================================================================================

    /**
     * Proves the fixture for [case] built what its state promises, before any comparison is made.
     *
     * This is the guard that matters most in the whole file. A differential matrix compares two answers
     * and passes when they agree -- including when they agree for a reason that has nothing to do with
     * the thing under test. If `do-with-target-fixture` silently created no row, all 150 cases in a
     * group would compare `NotFound` against `NotFound`, every assertion would hold, and the report
     * would show a green 342 having exercised one branch of the facade. So presence and absence are
     * asserted directly, by selecting the row.
     *
     * The brief asks that absence be **proved rather than assumed**, and it is: the bridge computes the
     * absent id as one past the model's current maximum (preferred over deleting a row that was just
     * created, which would leave the outcome dependent on whether the engine reuses a rolled-back
     * identity value), and this reads that id back to confirm nothing answers to it.
     *
     * `select-one` is used deliberately and is run OUTSIDE the principal scope: Toucan applies no
     * permission filtering, so what it reports is the row's existence rather than the caller's view of
     * it -- which is the only thing this assertion is about.
     */
    private fun assertFixtureShape(case: PermissionCase, fixture: Fixture) {
        val id = fixture.targetId
        val row = selectOneFn.invoke(itemModelKeywords.getValue(case.target), idKeyword, id)
        if (case.state == FixtureState.TARGET_ABSENT) {
            assertNull(
                row,
                "The ${case.state.bridgeState} fixture for ${itemModelName(case.target)} must resolve to " +
                    "no row, but id $id selected ${describe(row)}. The case would then be measuring a " +
                    "present target while claiming to measure an absent one.",
            )
            assertNull(
                fixture.collectionId,
                "The ${case.state.bridgeState} fixture creates nothing, so it must report no governing " +
                    "collection, but it reported ${fixture.collectionId}.",
            )
        } else {
            assertNotNull(
                row,
                "The ${case.state.bridgeState} fixture created no ${itemModelName(case.target)} row " +
                    "(id $id resolves to nothing), so this case would compare NotFound against NotFound " +
                    "and prove nothing about ${case.arity.facadeMethod}. Every state except " +
                    "${FixtureState.TARGET_ABSENT.bridgeState} creates its target.",
            )
        }
    }

    /**
     * Proves a content-validation fixture carries the collection `:type` its kind claims.
     *
     * Two assertions, and the second is not redundant on the first. Comparing the persisted `:type`
     * against what the fixture reported catches a fixture that set a type the database did not keep;
     * asserting presence or absence against the KIND catches the case where the fixture reported
     * nothing and the database has nothing, which the first comparison would wave through as
     * `null == null`. That second failure is the expensive one: a Library collection that is not
     * actually Library-typed turns the four enabled-enterprise cases -- the only four of the twelve
     * that can produce a rejection at all -- into four more copies of the no-op.
     */
    private fun assertCollectionShape(case: ContentCase, fixture: Fixture, collectionId: Long) {
        val row = selectOneFn.invoke(itemModelKeywords.getValue(TargetKind.COLLECTION), idKeyword, collectionId)
            as? ILookup
            ?: fail(
                "The ${case.kind.label} fixture reported collection id $collectionId, but selecting " +
                    "`:model/Collection` by that id produced nothing to read a `:type` from.",
            )
        val persisted = clojureName(row.valAt(typeKeyword))
        assertEquals(
            fixture.reportedCollectionType,
            persisted,
            "The fixture for ${case.kind.label} reported collection-type " +
                "${describe(fixture.reportedCollectionType)} but collection $collectionId persisted " +
                "${describe(persisted)}. The content check reads the persisted value, so the two must agree.",
        )
        if (case.kind.expectsLibraryType) {
            assertNotNull(
                persisted,
                "${case.kind.label} must carry a Library `:type`, but collection $collectionId has none. " +
                    "Without it the enabled-enterprise axis silently degenerates into the no-op and the " +
                    "four cases that are the whole content gate pass for the wrong reason.",
            )
        } else {
            assertNull(
                persisted,
                "${case.kind.label} must carry no `:type`, but collection $collectionId persisted " +
                    "${describe(persisted)}, which would make this the Library case over again rather " +
                    "than the ordinary-collection control it is here to be.",
            )
        }
    }

    // =================================================================================================
    // Region 7 -- the case model
    // =================================================================================================

    /** The two permission arities the boundary exposes, with the retained vars each one mirrors. */
    private enum class Arity(val facadeMethod: String, val entryPointVar: String, val permissionVar: String) {
        READ("checkRead", "read-check", "can-read?"),
        WRITE("checkWrite", "write-check", "can-write?"),
    }

    /**
     * The acting principals.
     *
     * Five make up the matrix; [API_KEY] is the sixth and is read-only, because an API-key principal
     * cannot be a group manager and the write arity adds nothing over what the session legs measure.
     *
     * [NO_ACCESS] is `:lucky`, not `:trashbird`: the latter's user row is `:active false` and the
     * session lookup filters on `[:= :user.is_active true]`, so no session for it can ever resolve --
     * the bridge rejects it with that explanation rather than letting it degrade into an anonymous
     * principal.
     *
     * [GROUP_MANAGER] earns its place by being the case a reconstructed principal gets wrong.
     * `with-current-user-fetch-user-for-id` (`src/metabase/request/session.clj:61-71`) selects five
     * aliased columns and carries neither `:is-group-manager?` nor `:permissions-set`, both of which
     * `do-with-current-user` binds -- so these 60 cases pass only because the probe composes the real
     * middleware rather than rebuilding a principal from a user id. They are the evidence for AAP
     * 0.7.3, not decoration on it.
     */
    private enum class Principal(val label: String) {
        RASTA("rasta, session (plain non-admin)"),
        CROWBERTO("crowberto, session (superuser)"),
        NO_ACCESS("lucky, session (no-access non-admin)"),
        UNAUTHENTICATED("nil (no principal bound)"),
        GROUP_MANAGER("rasta, session + group manager"),
        API_KEY("rasta, API key (x-api-key channel)"),
    }

    /**
     * The six fixture states of AAP 0.9.1.1.
     *
     * Each constant's [name] is what the bridge receives: `->keyword` lower-cases it and maps `_` to
     * `-`, so `COLLECTION_READWRITE_GRANTED` and `collection-readwrite-granted` are the same keyword.
     * [bridgeState] exists for failure messages, so a message names the state the way the bridge and the
     * AAP do rather than in Kotlin's shouting case.
     *
     * All three [AccessResult] values are reachable across this set, which is the point of it -- but
     * which value any particular cell produces is never written down here. Where the bridge's own table
     * offers a "typical result", it is orientation for a reader and no part of any assertion.
     */
    private enum class FixtureState(val label: String) {
        TARGET_ABSENT("target absent"),
        PRESENT_NO_PERMISSIONS("present, no permissions"),
        COLLECTION_READ_GRANTED("collection read granted"),
        COLLECTION_READWRITE_GRANTED("collection read-write granted"),
        ROOT_COLLECTION_BLOCKED("root-collection access blocked"),
        PARENT_COLLECTION_ARCHIVED("parent collection archived into the trash"),
        ;

        /** The state's canonical Clojure-side name, for failure messages. */
        val bridgeState: String get() = name.lowercase().replace('_', '-')
    }

    /**
     * The four collection shapes the content-validation cases run against: the three Library `:type`
     * values plus an ordinary collection.
     *
     * The Library types come from `src/metabase/collections/models/collection.clj:64,68,72`, and the
     * fixture states that set them are valid for the `collection` target kind only -- inserting a Card
     * or a Dashboard into a Library collection is itself refused when the feature is on, which would
     * fail the fixture for the wrong reason.
     *
     * [ORDINARY] borrows `PRESENT_NO_PERMISSIONS`, which for a collection target creates one plain
     * `:model/Collection` row and reports it as the governing collection. Permissions are irrelevant
     * to a content check -- it reads a `:type` and calls nothing -- so the state is chosen for the row
     * it creates and not for the access it grants.
     */
    private enum class CollectionKind(
        val fixtureState: String,
        val label: String,
        val expectsLibraryType: Boolean,
    ) {
        ORDINARY(FixtureState.PRESENT_NO_PERMISSIONS.name, "an ordinary collection", false),
        LIBRARY("COLLECTION_TYPE_LIBRARY", "a Library collection", true),
        LIBRARY_DATA("COLLECTION_TYPE_LIBRARY_DATA", "a Library 'Data' collection", true),
        LIBRARY_METRICS("COLLECTION_TYPE_LIBRARY_METRICS", "a Library 'Metrics' collection", true),
    }

    /**
     * The three implementations of `check-allowed-content` a content case can run against.
     *
     * [expectsEnterpriseImplementation] and [expectsLibraryFeature] are what
     * [assertContentAxisIsReal] checks: they describe the dispatcher's state, not an outcome.
     * [withContentAxis] documents why the third axis is driven by unregistering the implementation
     * rather than by a feature flag.
     */
    private enum class ContentAxis(
        val label: String,
        val expectsEnterpriseImplementation: Boolean,
        val expectsLibraryFeature: Boolean,
    ) {
        ENTERPRISE_FEATURE_ENABLED("enterprise implementation, :library enabled", true, true),
        ENTERPRISE_FEATURE_DISABLED("enterprise implementation, :library disabled", true, false),
        OSS_NO_OP("OSS no-op, enterprise implementation unregistered", false, true),
    }

    /** One permission cell: an arity, a target, a principal and a fixture state. */
    private data class PermissionCase(
        val arity: Arity,
        val target: TargetKind,
        val principal: Principal,
        val state: FixtureState,
    ) {
        /**
         * Names all four coordinates plus the retained vars the case is measured against.
         *
         * With 342 cases, "case 197 failed" is useless; a display name has to be readable on its own in
         * a CI log, which is why the container hierarchy's target and principal are repeated here.
         */
        val displayName: String
            get() = "${arity.facadeMethod}(${target.name}, id) vs $API_COMMON_NS/${arity.entryPointVar} " +
                "and ${arity.permissionVar} -- principal ${principal.label} -- ${state.label}"
    }

    /** One content-validation cell: a collection shape and an implementation axis. */
    private data class ContentCase(val kind: CollectionKind, val axis: ContentAxis) {
        val displayName: String
            get() = "checkAllowedContent(id) vs $COLLECTION_NS/$CHECK_ALLOWED_CONTENT_VAR -- " +
                "${kind.label} -- ${axis.label}"
    }

    // =================================================================================================
    // Region 8 -- case generation
    // =================================================================================================
    //
    // Generated from the enums rather than listed, so a member added to `TargetKind` -- the type most
    // likely to grow, since a sixth bookmarkable model would add one -- extends the matrix instead of
    // leaving a silent hole in it. `matrixArithmetic` then fails on the count, which is the intended
    // outcome: a new dimension should force a deliberate decision about the gate's size, not slide in.

    /** The five matrix principals. [Principal.API_KEY] is not among them; it has its own read-only group. */
    private val matrixPrincipals: List<Principal> = listOf(
        Principal.RASTA,
        Principal.CROWBERTO,
        Principal.NO_ACCESS,
        Principal.UNAUTHENTICATED,
        Principal.GROUP_MANAGER,
    )

    private val readCases: List<PermissionCase> by lazy { permissionCases(Arity.READ, matrixPrincipals) }

    private val writeCases: List<PermissionCase> by lazy { permissionCases(Arity.WRITE, matrixPrincipals) }

    private val apiKeyReadCases: List<PermissionCase> by lazy {
        permissionCases(Arity.READ, listOf(Principal.API_KEY))
    }

    private val contentCases: List<ContentCase> by lazy {
        CollectionKind.entries.flatMap { kind -> ContentAxis.entries.map { axis -> ContentCase(kind, axis) } }
    }

    /** Every generated case, used only by [matrixArithmetic] to assert the total and the distinctness. */
    private val allPermissionCases: List<PermissionCase> by lazy { readCases + writeCases + apiKeyReadCases }

    private fun permissionCases(arity: Arity, principals: List<Principal>): List<PermissionCase> =
        TargetKind.entries.flatMap { target ->
            principals.flatMap { principal ->
                FixtureState.entries.map { state -> PermissionCase(arity, target, principal, state) }
            }
        }

    // =================================================================================================
    // Region 9 -- harness bootstrap
    // =================================================================================================

    /**
     * Brings the retained harness up once, before any case runs.
     *
     * Three steps, each load-bearing:
     *
     *  1. `initialize-if-needed! :db`. Liquibase creates the application database; nothing here creates
     *     a table by hand, which is also what keeps the Exposed table definitions in `backend/bookmarks`
     *     honest. The function is variadic, keywordizes its steps and is internally guarded, so the call
     *     is idempotent and `"db"` is as good as `:db`.
     *  2. One bridge call, made here rather than left to the first case. Every public bridge function
     *     runs `ensure-harness!`, which completes the initialization status -- without which every
     *     session and API-key probe would resolve an anonymous principal, silently, with no error
     *     anywhere -- and warms the cached session tokens, but only when not already inside a
     *     transaction. `@BeforeAll` is the last point at which that is guaranteed: from the first case
     *     onwards the call arrives inside `with-temp`, and a token cached there would outlive the
     *     `:model/Session` row its transaction rolled back. Doing it here removes the dependency on
     *     which factory JUnit happens to run first.
     *  3. One invocation of the content-validation dispatcher, with a nil collection id. This is what
     *     loads the enterprise namespace: `dynamic-ee-oss-fn` requires it behind a `delay` on first
     *     invocation, so before any call the registry has no `:ee` slot at all. Reading the registry
     *     before that point would make [ContentAxis.ENTERPRISE_FEATURE_ENABLED] silently equivalent to
     *     the no-op. Driving it through the production dispatcher rather than requiring the namespace by
     *     name keeps this file's Clojure surface to the vars it already needs. A nil id is safe by
     *     construction: the enterprise implementation is guarded by `(when collection-id ...)` and the
     *     OSS one ignores both arguments.
     *
     * The registry shape is then asserted, because step 3 failing quietly is the difference between a
     * gate and a formality.
     */
    @BeforeAll
    fun bringUpTheRetainedHarness() {
        initializeIfNeededFn.invoke(DB_INITIALIZATION_STEP)
        withPrincipal(Principal.UNAUTHENTICATED) { }
        checkAllowedContentFn.invoke(collectionBookmarkKeyword, null)

        val entry = registryEntry()
            ?: fail(
                "After invoking `$COLLECTION_NS/$CHECK_ALLOWED_CONTENT_VAR` the $DEFENTERPRISE_NS registry " +
                    "still has no entry for $checkAllowedContentRegistryKey, so the `defenterprise` " +
                    "dispatch cannot be inspected and the three content axes cannot be told apart.",
            )
        assertNotNull(
            entry.valAt(ossKeyword),
            "The $DEFENTERPRISE_NS registry entry for $checkAllowedContentRegistryKey carries no " +
                "`$ossKeyword` implementation.",
        )
        assertNotNull(
            entry.valAt(eeKeyword),
            "The $DEFENTERPRISE_NS registry entry for $checkAllowedContentRegistryKey carries no " +
                "`$eeKeyword` implementation, so `metabase-enterprise` is not on the test classpath. " +
                "`backend/clojure-compat/build.gradle.kts` resolves the retained classpath with " +
                "`:ee:ee-dev` precisely so it is -- and without it four of the twelve content cases " +
                "would run the OSS no-op while claiming to run the enterprise validation.",
        )
    }

    // =================================================================================================
    // Region 10 -- the case runners
    // =================================================================================================

    /**
     * Runs one permission case: build the fixture, establish the principal, ask three times, compare.
     *
     * The nesting is fixture OUTSIDE principal, as `test_bridge.clj` recommends and for the reason it
     * gives: `*current-user-permissions-set*` is a delay realized once per binding, so a grant applied
     * after something in the same principal scope has already dereferenced it would not be visible.
     * Building the fixture first makes the grant's visibility independent of the order in which this
     * body happens to do things.
     *
     * The call order inside the principal scope is deliberate. The facade goes first, so it sees the
     * state exactly as the fixture left it. The constituent oracle goes second. The entry-point oracle
     * goes last, because it is the only one of the three with a side effect -- on the deny path it logs
     * and publishes `:event/read-permission-failure` -- and running it last means that side effect
     * cannot reach either value-producing call.
     */
    private fun runPermissionCase(case: PermissionCase) {
        withTargetFixture(case.target, case.state.name) { fixture ->
            assertFixtureShape(case, fixture)
            val id = fixture.targetId
            withPrincipal(case.principal) {
                val fromFacade = facadeDecision(case.arity, case.target, id, case)
                val viaConstituents = nativeDecisionViaConstituents(case.arity, case.target, id)
                val viaEntryPoint = nativeDecisionViaEntryPoint(case.arity, case.target, id)

                assertEquals(
                    viaConstituents,
                    viaEntryPoint,
                    "The two native oracles disagreed, so the case cannot say anything about the facade " +
                        "yet: `$API_COMMON_NS/${case.arity.entryPointVar}` said ${render(viaEntryPoint)} " +
                        "while `$TOUCAN_NS/$SELECT_ONE_VAR` + " +
                        "`$MODEL_INTERFACE_NS/${case.arity.permissionVar}` said ${render(viaConstituents)} " +
                        "for ${case.displayName} (id=$id). Those two are the same " +
                        "code path in the retained implementation, so a difference here is a finding " +
                        "about it and must be investigated before the facade is judged.",
                )
                assertEquals(
                    viaEntryPoint,
                    fromFacade,
                    "Interop Boundary fidelity failure. The native call answered " +
                        "${render(viaEntryPoint)} and BoundaryFacade.${case.arity.facadeMethod} answered " +
                        "${render(fromFacade)} for " +
                        "${case.displayName} (id=$id). AAP 0.10.1 allows zero discrepancies, and the " +
                        "three-valued result exists so that absent and denied stay distinguishable: " +
                        "collapsing them would turn every request for a non-existent target into a 403.",
                )
            }
        }
    }

    /**
     * Runs one content-validation case: build the collection, select the implementation, compare.
     *
     * No principal is established, and that is not an omission. `check-allowed-content` reads the target
     * collection's `:type` with `t2/select-one-fn` and calls no permission predicate, so its answer does
     * not depend on who is asking; Toucan applies no permission filtering, so the read succeeds
     * unbound. Wrapping these twelve cases in a principal would add a variable the operation does not
     * have.
     *
     * The fixture is built outside the axis scope so a Library-typed collection is inserted with the
     * `:library` feature off. Inserting one with the feature on can trip the very validation under test
     * from a `before-insert` hook, which would fail the fixture for the wrong reason. The check itself
     * reads only what is already persisted, so the axis needs to cover the call and nothing else.
     */
    private fun runContentCase(case: ContentCase) {
        withTargetFixture(TargetKind.COLLECTION, case.kind.fixtureState) { fixture ->
            val collectionId = fixture.collectionId
                ?: fail(
                    "The ${case.kind.label} fixture reported no governing collection, but " +
                        "checkAllowedContent takes a collection id and the `collection` target kind is " +
                        "always its own governing collection.",
                )
            assertCollectionShape(case, fixture, collectionId)
            withContentAxis(case.axis) {
                val fromFacade = facadeContentCheck(collectionId, case)
                val native = nativeContentCheck(collectionId)

                assertEquals(
                    native,
                    fromFacade,
                    "Interop Boundary fidelity failure on content validation. The native call answered " +
                        "${render(native)} and BoundaryFacade.checkAllowedContent answered " +
                        "${render(fromFacade)} for " +
                        "${case.displayName} (collection=$collectionId). When the answer is a rejection " +
                        "the message must be the exception's own message: `ex-data` carries only " +
                        "`:status-code`, so a facade reading the text from there yields a 400 with an " +
                        "empty body.",
                )
                if (native is ContentCheck.Rejected) {
                    assertTrue(
                        native.message.isNotBlank(),
                        "The native rejection for ${case.displayName} carried a blank message. The " +
                            "module returns that text verbatim as a 400 body, so a blank one is a broken " +
                            "contract however faithfully the facade reproduces it.",
                    )
                }
            }
        }
    }

    // =================================================================================================
    // Region 11 -- the four test factories
    // =================================================================================================
    //
    // `@TestFactory` rather than `@ParameterizedTest`: `junit-jupiter-params` is not on this module's
    // classpath, so `@MethodSource` does not exist here. That constraint turns out to suit the gate,
    // because a `DynamicContainer` tree puts the arithmetic AAP 0.10.2 asks for straight into the test
    // report -- one node per target, one per principal beneath it, one leaf per state -- instead of
    // leaving 150 cases as an opaque number.
    //
    // Each factory checks its own size before returning. `failOnNoDiscoveredTests = true` in the root
    // build catches a class that discovers nothing, but not a factory that returns an empty or
    // short-changed stream, and a silently smaller matrix is precisely the failure that would let this
    // gate be reported as passed while measuring less than it claims.

    @TestFactory
    @DisplayName("checkRead parity: 5 targets x 5 principals x 6 states = 150 differential cases")
    fun checkReadParity(): List<DynamicNode> = permissionNodes(readCases, EXPECTED_PERMISSION_CASES, "checkRead")

    @TestFactory
    @DisplayName("checkWrite parity: 5 targets x 5 principals x 6 states = 150 differential cases")
    fun checkWriteParity(): List<DynamicNode> = permissionNodes(writeCases, EXPECTED_PERMISSION_CASES, "checkWrite")

    /**
     * The API-key leg: 30 read cases and no write cases.
     *
     * The principal differs from the `:rasta` session leg in the authentication CHANNEL alone -- same
     * user, resolved from an `x-api-key` header instead of a session key -- which is the only thing
     * these thirty cases are here to measure.
     */
    @TestFactory
    @DisplayName("checkRead parity, API-key principal: 5 targets x 6 states = 30 differential cases")
    fun checkReadApiKeyParity(): List<DynamicNode> =
        permissionNodes(apiKeyReadCases, EXPECTED_API_KEY_CASES, "checkRead/api-key")

    @TestFactory
    @DisplayName("checkAllowedContent parity: 4 collection kinds x 3 implementations = 12 differential cases")
    fun checkAllowedContentParity(): List<DynamicNode> {
        check(contentCases.size == EXPECTED_CONTENT_CASES) {
            "The checkAllowedContent group generated ${contentCases.size} cases, not " +
                "$EXPECTED_CONTENT_CASES. AAP 0.9.1.1 fixes it at four collection kinds times three " +
                "implementation axes, so a different number means a dimension changed size."
        }
        val nodes: List<DynamicNode> = contentCases.groupBy { it.kind }.map { (kind, perKind) ->
            DynamicContainer.dynamicContainer(
                "${kind.label} (${perKind.size} cases)",
                perKind.map { case -> DynamicTest.dynamicTest(case.displayName) { runContentCase(case) } },
            )
        }
        check(nodes.isNotEmpty()) { "The checkAllowedContent group discovered no cases at all." }
        return nodes
    }

    /**
     * Builds the container tree for one permission group: group -> target -> principal -> state.
     *
     * The counts are written into the container names, so the report reads 5 targets of 30, each 5
     * principals of 6, without anyone adding it up by hand.
     */
    private fun permissionNodes(
        cases: List<PermissionCase>,
        expected: Int,
        group: String,
    ): List<DynamicNode> {
        check(cases.size == expected) {
            "The $group group generated ${cases.size} cases, not $expected. AAP 0.9.1.1 fixes the " +
                "permission matrix at ${TargetKind.entries.size} targets x principals x " +
                "${FixtureState.entries.size} states, so a different number means a dimension was added, " +
                "dropped or duplicated -- and the gate would then measure something other than what it " +
                "reports."
        }
        val nodes: List<DynamicNode> = cases.groupBy { it.target }.map { (target, perTarget) ->
            DynamicContainer.dynamicContainer(
                "${target.name} -> :model/${itemModelName(target)} (${perTarget.size} cases)",
                perTarget.groupBy { it.principal }.map { (principal, perPrincipal) ->
                    DynamicContainer.dynamicContainer(
                        "${principal.label} (${perPrincipal.size} cases)",
                        perPrincipal.map { case ->
                            DynamicTest.dynamicTest(case.displayName) { runPermissionCase(case) }
                        },
                    )
                },
            )
        }
        check(nodes.isNotEmpty()) { "The $group group discovered no cases at all." }
        return nodes
    }

    // =================================================================================================
    // Region 12 -- the two currentUserId() assertions
    // =================================================================================================

    /**
     * On the bound thread, [BoundaryFacade.currentUserId] equals the native deref -- on the same thread.
     *
     * Three things are asserted, and each closes a distinct failure:
     *
     *  * the callback runs on the calling thread. AAP 0.7.3 prohibits any executor, async servlet,
     *    `CompletableFuture` or thread pool between the Ring handler and the controller, because
     *    `*current-user-id*` is a thread-local binding and a hand-off silently loses it. Capturing the
     *    thread outside and comparing it inside is what makes a future hand-off fail this test rather
     *    than fail in production;
     *  * the native identity is NOT null. Without this the comparison below could hold as
     *    `null == null` -- a probe that resolved no principal and a facade that read nothing would agree
     *    perfectly, and the assertion that looks like the point of the test would be vacuous;
     *  * the facade's answer equals the native deref. Compared against the deref rather than against the
     *    user id the probe was asked for, because the facade's contract is to report the binding on this
     *    thread, and asserting against an id fetched some other way would test the fetch instead.
     */
    @Test
    @DisplayName("currentUserId(): on the bound thread it equals the native deref of *current-user-id*")
    fun currentUserIdOnTheBoundThread() {
        val callingThread = Thread.currentThread()
        withSessionPrincipal(TEST_USER_RASTA) {
            assertSame(
                callingThread,
                Thread.currentThread(),
                "The principal probe invoked its callback on a different thread. " +
                    "`$API_COMMON_NS/$CURRENT_USER_ID_VAR` is a thread-local binding, so nothing may sit " +
                    "between the request thread and the facade -- no executor, no async dispatch, no " +
                    "thread pool.",
            )
            val native = nativeCurrentUserId()
            assertNotNull(
                native,
                "The session probe bound no principal: `$API_COMMON_NS/$CURRENT_USER_ID_VAR` is still nil " +
                    "inside the callback. Every comparison in this test would then pass as null == null " +
                    "while proving nothing at all.",
            )
            assertEquals(
                native,
                facade.currentUserId(),
                "BoundaryFacade.currentUserId() disagreed with a native deref of " +
                    "`$API_COMMON_NS/$CURRENT_USER_ID_VAR` on the same thread, in the same binding scope.",
            )
        }
    }

    /**
     * Off the bound thread -- and under the explicit `nil` principal -- [BoundaryFacade.currentUserId]
     * is `null`.
     *
     * Both halves are asserted because they fail differently. Outside any probe the Var still holds its
     * `nil` root, so a facade that fell back to a cached or ambient identity would be caught. Inside
     * `do-with-nil-principal` the Var is bound to nil deterministically, whatever was bound outside it,
     * which is the case a credential-less request produces in production -- and the bridge passes the
     * credential-less request map rather than `nil` there, because `do-with-current-user` given `nil`
     * binds a permissions-set delay that throws on first deref.
     */
    @Test
    @DisplayName("currentUserId(): off the bound thread and under the nil principal it is null")
    fun currentUserIdOffTheBoundThread() {
        assertNull(
            nativeCurrentUserId(),
            "`$API_COMMON_NS/$CURRENT_USER_ID_VAR` is not nil outside any principal scope, so this test " +
                "cannot distinguish an unbound facade from a bound one. A previous case leaked a binding.",
        )
        assertNull(
            facade.currentUserId(),
            "BoundaryFacade.currentUserId() returned a user id with no principal bound. The var's root " +
                "value is nil, so the facade is reading something other than the binding on this thread.",
        )

        val callingThread = Thread.currentThread()
        withPrincipal(Principal.UNAUTHENTICATED) {
            assertSame(
                callingThread,
                Thread.currentThread(),
                "The nil-principal probe invoked its callback on a different thread.",
            )
            assertNull(
                nativeCurrentUserId(),
                "`$API_COMMON_NS/$CURRENT_USER_ID_VAR` is not nil inside the nil-principal probe, which " +
                    "is the one scope guaranteed to bind it to nil.",
            )
            assertNull(
                facade.currentUserId(),
                "BoundaryFacade.currentUserId() returned a user id inside the nil-principal probe, where " +
                    "a credential-less request binds nothing.",
            )
        }
    }

    // =================================================================================================
    // Region 12b -- the read-denial audit event
    // =================================================================================================
    //
    // `api/read-check` does not merely throw a 403. On the denial path it catches the `ExceptionInfo` it
    // just threw, logs, publishes `:event/read-permission-failure` with
    // `{:user-id ... :object ... :has-access false}`, and rethrows
    // (`src/metabase/api/common.clj:339-346`). That publication is load-bearing:
    // `src/metabase/view_log/events/view_log.clj:229-240` subscribes to the derived topic and, for a
    // `:model/Card` or a `:model/Dashboard` only, turns the event into a `view_log` row. A facade that
    // returned the right `AccessResult` and published nothing would leave the ported endpoint quieter
    // than the retained one on a security-relevant event -- invisible to every value-comparing case in
    // this file, and invisible on the wire, which is precisely why it needs its own assertions.
    //
    // ## What is observed, and why it is the strongest thing reachable here
    //
    // The event itself is a Methodical multimethod dispatch with no return value, so there is nothing to
    // capture without installing an auxiliary method -- global mutation this harness will not perform for
    // an observation it can make honestly. What IS reachable is the retained CONSEQUENCE: a `view_log`
    // row. Two conditions make it appear synchronously, both established rather than assumed:
    //
    //  * `premium-features/log-enabled?` must pass (`view_log.clj:109`), which
    //    `src/metabase/premium_features/token_check.clj:710-713` satisfies from the `:audit-app` feature;
    //  * `metabase.batch-processing.impl/submit!` must take its synchronous branch, which either an
    //    open transaction or the `synchronous-batch-updates` setting gives it
    //    (`src/metabase/batch_processing/impl.clj:55-58`). Four of the five cases below satisfy the
    //    first arm from `with-temp`; the `target-absent` case opens no transaction, so
    //    [withSynchronousBatchUpdates] supplies the second. [assertBatchUpdatesAreSynchronous] asserts
    //    the disjunction per case rather than trusting either.
    //
    // ## Differential, like everything else in this file
    //
    // No assertion below says "the facade must write one row". Each measures the rows the FACADE call
    // added and the rows the retained ENTRY POINT added, on the same fixture under the same principal,
    // and requires them equal -- so the retained implementation remains the oracle for its own side
    // effect. The one expectation written in Kotlin is the finding's own contract, that a row appears on
    // the `Denied` outcome and on no other, and the model filter that governs it is read off the
    // subscriber cited above rather than invented.

    /**
     * One audit case: a target, a fixture state, and whether the retained subscriber covers the model.
     *
     * [subscribed] is not an outcome prediction. It restates
     * `(#{:model/Card :model/Dashboard} (t2/model object))` from `view_log.clj:235`, which is a filter
     * on the model and nothing else -- so a `Denied` collection publishes the same event and writes no
     * row, and asserting that is what distinguishes "the retained event was published" from "something
     * inserted a `view_log` row".
     */
    private data class AuditCase(
        val target: TargetKind,
        val state: FixtureState,
        val subscribed: Boolean,
        val label: String,
    )

    /**
     * The five audit cases, chosen to make each of the three outcomes and both sides of the subscriber
     * filter observable in one run.
     *
     * `rasta` is the principal throughout: it is the only one for which the fixture states below produce
     * more than one distinct outcome, and holding the principal fixed keeps each row about the outcome
     * and the model rather than about identity, which the 342-case matrix already covers exhaustively.
     */
    private val auditCases: List<AuditCase> = listOf(
        AuditCase(TargetKind.CARD, FixtureState.PRESENT_NO_PERMISSIONS, true, "a denied Card read"),
        AuditCase(TargetKind.DASHBOARD, FixtureState.PRESENT_NO_PERMISSIONS, true, "a denied Dashboard read"),
        AuditCase(TargetKind.COLLECTION, FixtureState.PRESENT_NO_PERMISSIONS, false, "a denied Collection read"),
        AuditCase(TargetKind.CARD, FixtureState.TARGET_ABSENT, true, "a Card read of an absent row"),
        AuditCase(TargetKind.CARD, FixtureState.COLLECTION_READ_GRANTED, true, "a permitted Card read"),
    )

    /**
     * How many permission-failure `view_log` rows [userId] currently has.
     *
     * `:has_access false` narrows the count to permission failures, which is the column
     * `generate-view` fills from the event's `:has-access` key. No `:model` or `:model_id` condition:
     * every assertion here reads a DELTA across a single call, and a delta needs no further filter --
     * whereas filtering on `model_id` would have to contend with a Card and a Dashboard legitimately
     * sharing an integer id across two tables.
     */
    private fun viewLogDenialRows(userId: Int): Long {
        val counted = countFn.invoke(
            viewLogModelKeyword,
            userIdColumnKeyword,
            userId,
            hasAccessColumnKeyword,
            false,
        )
        return (counted as? Number)?.toLong()
            ?: fail(
                "`$TOUCAN_NS/$COUNT_VAR` on `:$MODEL_KEYWORD_NS/$VIEW_LOG_MODEL_NAME` returned " +
                    "${describe(counted)} instead of a number, so no audit assertion in this region can " +
                    "be trusted.",
            )
    }

    /**
     * Runs [body] with everything the audit observation needs: `:audit-app` on, batch processing
     * synchronous.
     *
     * Both conditions belong together because neither alone makes the row observable -- `log-enabled?`
     * decides whether the event is turned into a submission at all
     * (`src/metabase/view_log/events/view_log.clj:109`), and the synchronous branch decides whether the
     * submission reaches the table before the count runs.
     */
    private fun <T> withAuditObservation(body: () -> T): T =
        withSynchronousBatchUpdates { withPremiumFeatures(listOf(AUDIT_APP_FEATURE_NAME), body) }

    /**
     * Runs [body] with batch processing forced synchronous, restoring the previous value afterwards.
     *
     * The restore writes the original value back when it was set and clears the setting when it was the
     * default, so the `setting` table ends as it began. `nil` is what `defsetting`'s setter takes to
     * clear a value, and clearing is indistinguishable from an explicit `false` here because `false` is
     * this setting's declared default (`src/metabase/batch_processing/settings.clj:10`).
     *
     * One consequence worth naming: with the flag on and no transaction open -- the `target-absent`
     * case -- a wrongly published event would write a row that OUTLIVES the test rather than rolling
     * back. That only happens on a failure, and a failure that leaves evidence is preferable to one that
     * disappears; the alternative, leaving that case asynchronous, hides the failure entirely.
     */
    private fun <T> withSynchronousBatchUpdates(body: () -> T): T {
        val original = clojureTruthy(synchronousBatchUpdatesFn.invoke())
        setSynchronousBatchUpdatesFn.invoke(true)
        return try {
            body()
        } finally {
            setSynchronousBatchUpdatesFn.invoke(if (original) true else null)
        }
    }

    /**
     * Asserts the `view_log` insert will happen before the measurement reads it.
     *
     * This mirrors `metabase.batch-processing.impl/submit!`'s own condition rather than a proxy for it:
     * `(or (synchronous-batch-updates) (mdb/in-transaction?))`
     * (`src/metabase/batch_processing/impl.clj:55-58`). Asserting the real disjunction is what keeps the
     * guard honest as fixtures change -- four of the five cases satisfy the second arm from `with-temp`
     * and the fifth satisfies the first from [withSynchronousBatchUpdates], and the guard does not care
     * which.
     *
     * The failure it exists for is silent by construction: with neither arm true, the row is queued for
     * up to twenty seconds (`src/metabase/view_log/events/view_log.clj:84,95-99`), every delta in this
     * region reads zero, and every equality between two zeroes holds.
     */
    private fun assertBatchUpdatesAreSynchronous(where: String) {
        val flagged = clojureTruthy(synchronousBatchUpdatesFn.invoke())
        val transactional = clojureTruthy(inTransactionFn.invoke())
        assertTrue(
            flagged || transactional,
            "Batch processing is asynchronous while measuring $where: " +
                "`$BATCH_SETTINGS_NS/$SYNCHRONOUS_BATCH_UPDATES_VAR` is $flagged and " +
                "`$APP_DB_CORE_NS/$IN_TRANSACTION_VAR` is $transactional. " +
                "`metabase.batch-processing.impl/submit!` writes the `view_log` row immediately only " +
                "when one of those holds (`src/metabase/batch_processing/impl.clj:55-58`); otherwise the " +
                "row is queued for up to 20 seconds, every delta in this region reads zero, and every " +
                "equality here is satisfied while proving nothing.",
        )
    }

    /**
     * The gate: a denied Card read publishes the retained event, and publishes exactly what
     * `api/read-check` publishes.
     *
     * Three assertions, each closing a different failure. The outcome is compared against the native
     * entry point, so this case cannot pass on a fixture that stopped denying. The facade's row count is
     * compared against the entry point's, which is the fidelity claim. And the count is asserted
     * non-zero, which is what stops the comparison from holding as `0 == 0` -- the shape every other
     * assertion in this region would take if the publication were dropped again.
     */
    @Test
    @DisplayName("checkRead: a denied Card read publishes the same audit event api/read-check publishes")
    fun deniedReadPublishesTheRetainedAuditEvent() {
        withAuditObservation {
            withTargetFixture(TargetKind.CARD, FixtureState.PRESENT_NO_PERMISSIONS.name) { fixture ->
                val id = fixture.targetId
                withSessionPrincipal(TEST_USER_RASTA) {
                    assertBatchUpdatesAreSynchronous("a denied Card read")
                    val userId = assertNotNull(
                        facade.currentUserId(),
                        "The session probe bound no principal, so there is no `user_id` to count " +
                            "`view_log` rows for and this case would measure nothing.",
                    )

                    val before = viewLogDenialRows(userId)
                    val fromFacade = facade.checkRead(TargetKind.CARD, id)
                    val afterFacade = viewLogDenialRows(userId)
                    val viaEntryPoint = nativeDecisionViaEntryPoint(Arity.READ, TargetKind.CARD, id)
                    val afterNative = viewLogDenialRows(userId)

                    assertEquals(
                        viaEntryPoint,
                        fromFacade,
                        "The fixture did not produce a denial: `$API_COMMON_NS/$READ_CHECK_VAR` said " +
                            "${render(viaEntryPoint)} and the facade said ${render(fromFacade)} for Card " +
                            "$id. Until both deny, this case says nothing about the audit event.",
                    )
                    assertEquals(
                        AccessResult.Denied,
                        fromFacade,
                        "This case exists to exercise the DENY path, and the fixture " +
                            "${FixtureState.PRESENT_NO_PERMISSIONS.bridgeState} answered " +
                            "${render(fromFacade)} instead. Fix the fixture rather than the assertion: " +
                            "with any other outcome the row counts below are all zero and prove nothing.",
                    )
                    assertEquals(
                        1L,
                        afterFacade - before,
                        "BoundaryFacade.checkRead denied Card $id and wrote " +
                            "${afterFacade - before} permission-failure `view_log` rows for user " +
                            "$userId, where the retained deny path writes exactly one. The facade must " +
                            "publish `:event/read-permission-failure` with the instance it dispatched " +
                            "`$CAN_READ_VAR` on -- an id in `:object` would make " +
                            "`view_log.clj:235`'s model filter miss and lose the row silently.",
                    )
                    assertEquals(
                        afterNative - afterFacade,
                        afterFacade - before,
                        "The facade and `$API_COMMON_NS/$READ_CHECK_VAR` produced different numbers of " +
                            "audit rows for the same denied Card $id: the facade " +
                            "${afterFacade - before}, the retained entry point " +
                            "${afterNative - afterFacade}. The retained path is the oracle for its own " +
                            "side effect, so any difference is the finding this case exists to catch.",
                    )
                }
            }
        }
    }

    /**
     * Runs one [AuditCase] and returns what it observed: its label, its outcome, and the number of
     * permission-failure `view_log` rows the FACADE call added.
     *
     * The three per-case assertions live here rather than in the caller because each is a statement
     * about this case alone -- that both paths agreed on the outcome, that they wrote the same number
     * of rows, and that the number is the one the outcome and the subscriber's model filter imply. The
     * statements about the SET of cases stay in the caller, which is where they are meaningful.
     *
     * Both row counts are read around each call separately, so the facade's rows and the entry point's
     * are attributed rather than summed. The facade is called first, then the entry-point oracle; the
     * only side effect either has is appending a row, so neither can influence the other's decision.
     */
    private fun measureAuditCase(case: AuditCase): Triple<String, AccessResult, Long> =
        withTargetFixture(case.target, case.state.name) { fixture ->
            val id = fixture.targetId
            withSessionPrincipal(TEST_USER_RASTA) {
                assertBatchUpdatesAreSynchronous(case.label)
                val userId = assertNotNull(
                    facade.currentUserId(),
                    "The session probe bound no principal while measuring ${case.label}.",
                )

                val before = viewLogDenialRows(userId)
                val fromFacade = facade.checkRead(case.target, id)
                val afterFacade = viewLogDenialRows(userId)
                val viaEntryPoint = nativeDecisionViaEntryPoint(Arity.READ, case.target, id)
                val afterNative = viewLogDenialRows(userId)

                val facadeRows = afterFacade - before
                val nativeRows = afterNative - afterFacade

                assertEquals(
                    viaEntryPoint,
                    fromFacade,
                    "${case.label}: the facade said ${render(fromFacade)} and " +
                        "`$API_COMMON_NS/$READ_CHECK_VAR` said ${render(viaEntryPoint)} for " +
                        "${itemModelName(case.target)} $id, so the two calls are not on the same " +
                        "path and their audit rows cannot be compared.",
                )
                assertEquals(
                    nativeRows,
                    facadeRows,
                    "${case.label}: the facade wrote $facadeRows permission-failure `view_log` " +
                        "rows and `$API_COMMON_NS/$READ_CHECK_VAR` wrote $nativeRows for the " +
                        "same ${itemModelName(case.target)} $id, outcome ${render(fromFacade)}. " +
                        "The retained path is the oracle for its own side effect.",
                )

                val expected = if (fromFacade == AccessResult.Denied && case.subscribed) 1L else 0L
                assertEquals(
                    expected,
                    facadeRows,
                    "${case.label}: expected $expected audit rows and saw $facadeRows. The " +
                        "contract is that `:event/read-permission-failure` is published on the " +
                        "Denied outcome and on no other -- never on NotFound, where no instance " +
                        "was even fetched, and never on Allowed -- and that a row follows only " +
                        "for the models `view_log.clj:235` filters to " +
                        "(`:$MODEL_KEYWORD_NS/Card`, `:$MODEL_KEYWORD_NS/Dashboard`). Observed " +
                        "outcome ${render(fromFacade)}, subscribed model ${case.subscribed}.",
                )

                Triple(case.label, fromFacade, facadeRows)
            }
        }

    /**
     * The event is published on the `Denied` outcome and on no other, and only the retained subscriber
     * decides whether a row follows.
     *
     * Five cases in one test rather than five tests, because the anti-vacuity check at the end is a
     * statement about the SET: without it, a facade that published nothing would satisfy every
     * `deltaFacade == deltaNative` here as `0 == 0`, and a subscriber filter that had stopped working
     * would look identical to one that never matched.
     */
    @Test
    @DisplayName("checkRead: an audit row appears on the Denied outcome only, for the subscribed models only")
    fun auditRowsTrackTheOutcomeAndTheSubscribedModels() {
        val observed = withAuditObservation { auditCases.map(::measureAuditCase) }

        assertEquals(
            auditCases.size,
            observed.size,
            "Only ${observed.size} of ${auditCases.size} audit cases ran, so the coverage below is not " +
                "the coverage this test claims.",
        )
        assertTrue(
            observed.any { (_, outcome, rows) -> outcome == AccessResult.Denied && rows == 1L },
            "No case produced an audit row. Every `deltaFacade == deltaNative` above then held as " +
                "0 == 0, which is exactly the shape a dropped publication takes -- so this set proved " +
                "nothing. Observed: $observed.",
        )
        assertTrue(
            observed.any { (_, outcome, rows) -> outcome == AccessResult.Denied && rows == 0L },
            "No case produced a denial WITHOUT an audit row, so `view_log.clj:235`'s model filter was " +
                "never exercised and a row appearing for every denial would have passed. Observed: " +
                "$observed.",
        )
        assertTrue(
            observed.any { (_, outcome, _) -> outcome == AccessResult.NotFound },
            "No case produced NotFound, so the assertion that an absent row publishes nothing was " +
                "never reached. Observed: $observed.",
        )
        assertTrue(
            observed.any { (_, outcome, _) -> outcome == AccessResult.Allowed },
            "No case produced Allowed, so the assertion that a permitted read publishes nothing was " +
                "never reached. Observed: $observed.",
        )
    }

    /**
     * `checkWrite` publishes no `:event/read-permission-failure`, and this assertion's limit is stated
     * rather than glossed.
     *
     * What it proves: a denied `checkWrite` adds no permission-failure `view_log` row, so the READ topic
     * was not published from the write arity -- which is the contract, since that topic's `:object`
     * would be attributed to a read that never happened.
     *
     * What it cannot prove: that nothing at all was published. `api/write-check` publishes
     * `:event/write-permission-failure` (`src/metabase/api/common.clj:361-366`) and
     * `view_log.clj:226-240` derives a subscriber for the READ topic only, so the write topic writes no
     * `view_log` row either -- and a zero delta therefore cannot distinguish "published the write topic"
     * from "published nothing". Distinguishing them needs an auxiliary method on the multimethod, i.e.
     * global mutation of the dispatch table, which this harness does not perform for an observation it
     * can make honestly. The write arity has no production caller (AAP 0.9.3 C-7), so the ambiguity is
     * currently unobservable in any case; [BoundaryFacadeImpl.checkWrite] records the decision and the
     * condition under which it must be revisited.
     */
    @Test
    @DisplayName("checkWrite: a denial publishes no :event/read-permission-failure")
    fun deniedWritePublishesNoReadPermissionFailure() {
        withAuditObservation {
            withTargetFixture(TargetKind.CARD, FixtureState.PRESENT_NO_PERMISSIONS.name) { fixture ->
                val id = fixture.targetId
                withSessionPrincipal(TEST_USER_RASTA) {
                    assertBatchUpdatesAreSynchronous("a denied Card write")
                    val userId = assertNotNull(
                        facade.currentUserId(),
                        "The session probe bound no principal, so this case would measure nothing.",
                    )

                    val before = viewLogDenialRows(userId)
                    val fromFacade = facade.checkWrite(TargetKind.CARD, id)
                    val afterFacade = viewLogDenialRows(userId)

                    assertEquals(
                        AccessResult.Denied,
                        fromFacade,
                        "This case exists to exercise the write DENY path and the facade answered " +
                            "${render(fromFacade)} for Card $id. With any other outcome the row count " +
                            "below is trivially zero.",
                    )
                    assertEquals(
                        0L,
                        afterFacade - before,
                        "BoundaryFacade.checkWrite denied Card $id and added ${afterFacade - before} " +
                            "permission-failure `view_log` rows. It must publish no " +
                            "`:event/read-permission-failure`: that topic's `:object` would be recorded " +
                            "as a denied READ of a row nobody tried to read.",
                    )
                }
            }
        }
    }

    // =================================================================================================
    // Region 13 -- the arithmetic self-check
    // =================================================================================================

    /**
     * Asserts the matrix is the size AAP 0.9.1.1 specifies: 150 + 150 + 30 + 12 = 342.
     *
     * A dropped dimension does not fail a differential matrix -- it shrinks it, quietly, and the report
     * still shows every case passing. This test is what turns that into a failure, so each dimension is
     * asserted on its own before the totals, and the cases are checked for distinctness as well: a
     * duplicated dimension keeps the count right while covering less than it claims.
     */
    @Test
    @DisplayName("matrix arithmetic: 150 + 150 + 30 + 12 = 342 cases, with no dimension dropped")
    fun matrixArithmetic() {
        assertMatrixDimensions()

        assertEquals(EXPECTED_PERMISSION_CASES, readCases.size, "checkRead group size")
        assertEquals(EXPECTED_PERMISSION_CASES, writeCases.size, "checkWrite group size")
        assertEquals(EXPECTED_API_KEY_CASES, apiKeyReadCases.size, "checkRead/api-key group size")
        assertEquals(EXPECTED_CONTENT_CASES, contentCases.size, "checkAllowedContent group size")

        val total = allPermissionCases.size + contentCases.size
        assertEquals(
            EXPECTED_TOTAL_CASES,
            total,
            "The facade fidelity gate is $EXPECTED_TOTAL_CASES cases -- " +
                "$EXPECTED_PERMISSION_CASES + $EXPECTED_PERMISSION_CASES + $EXPECTED_API_KEY_CASES + " +
                "$EXPECTED_CONTENT_CASES. Any other number means a dimension was dropped (AAP 0.10.2).",
        )

        assertEquals(
            allPermissionCases.size,
            allPermissionCases.distinct().size,
            "Two permission cases are identical, so the matrix covers less than its count suggests.",
        )
        assertEquals(
            contentCases.size,
            contentCases.distinct().size,
            "Two content cases are identical, so the group covers less than its count suggests.",
        )
        assertEquals(
            allPermissionCases.size,
            allPermissionCases.map { it.displayName }.distinct().size,
            "Two permission cases share a display name, which would make a failure impossible to " +
                "attribute to a cell.",
        )
    }

    /**
     * Asserts the size of each individual dimension, so a dropped one is named rather than merely
     * subtracted from the total.
     *
     * Split out of [matrixArithmetic] because the two halves answer different questions: this one is
     * about the axes AAP 0.9.1.1 specifies, the caller is about the products they multiply out to.
     */
    private fun assertMatrixDimensions() {
        assertEquals(
            EXPECTED_TARGETS,
            TargetKind.entries.size,
            "TargetKind must have $EXPECTED_TARGETS members -- card, dashboard, collection, document and " +
                "exploration, from the lookup map at src/metabase/bookmarks/api.clj:25-31. Three would " +
                "reject POST /api/bookmark/document/:id and /exploration/:id outright.",
        )
        assertEquals(
            EXPECTED_MATRIX_PRINCIPALS,
            matrixPrincipals.size,
            "The permission matrix needs $EXPECTED_MATRIX_PRINCIPALS principals: rasta, crowberto, a " +
                "no-access user, nil and a group manager.",
        )
        assertEquals(
            EXPECTED_STATES,
            FixtureState.entries.size,
            "The permission matrix needs $EXPECTED_STATES states: target absent, present with no " +
                "permissions, collection read granted, collection read-write granted, root-collection " +
                "access blocked, and parent collection archived into the trash.",
        )
        assertEquals(
            EXPECTED_COLLECTION_KINDS,
            CollectionKind.entries.size,
            "Content validation needs $EXPECTED_COLLECTION_KINDS collection kinds: the three Library " +
                "types plus an ordinary collection.",
        )
        assertEquals(
            EXPECTED_CONTENT_AXES,
            ContentAxis.entries.size,
            "Content validation needs $EXPECTED_CONTENT_AXES implementation axes: enterprise with the " +
                ":library feature, enterprise without it, and the OSS no-op.",
        )
        assertEquals(
            EXPECTED_ARITIES,
            Arity.entries.size,
            "The boundary exposes $EXPECTED_ARITIES permission arities, checkRead and checkWrite. " +
                "checkWrite is asserted here even though no /api/bookmark path calls it, because the " +
                "request's Interop Boundary names can-write? (AAP 0.9.3 C-7).",
        )
    }

    // =================================================================================================
    // Names, counts and statuses
    // =================================================================================================

    private companion object {

        // Case counts. Every one of these is a figure AAP 0.9.1.1 states, not a figure this file chose.
        const val EXPECTED_TARGETS = 5
        const val EXPECTED_MATRIX_PRINCIPALS = 5
        const val EXPECTED_STATES = 6
        const val EXPECTED_COLLECTION_KINDS = 4
        const val EXPECTED_CONTENT_AXES = 3
        const val EXPECTED_ARITIES = 2
        const val EXPECTED_PERMISSION_CASES = 150
        const val EXPECTED_API_KEY_CASES = 30
        const val EXPECTED_CONTENT_CASES = 12
        const val EXPECTED_TOTAL_CASES = 342

        // The three statuses the retained paths produce. `check-one` puts all of them in `ex-data` under
        // `:status-code` (src/metabase/api/common.clj:142-150).
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404

        // Namespaces. Held as constants so a failure message names the same var the resolution used, and
        // so the sanctioned interop surface of this harness can be read off one block.
        const val CLOJURE_CORE_NS = "clojure.core"
        const val APP_DB_CORE_NS = "metabase.app-db.core"
        const val BATCH_SETTINGS_NS = "metabase.batch-processing.settings"
        const val API_COMMON_NS = "metabase.api.common"
        const val MODEL_INTERFACE_NS = "metabase.models.interface"
        const val TOUCAN_NS = "toucan2.core"
        const val COLLECTION_NS = "metabase.collections.models.collection"
        const val DEFENTERPRISE_NS = "metabase.premium-features.defenterprise"
        const val TOKEN_CHECK_NS = "metabase.premium-features.token-check"
        const val PREMIUM_TEST_UTIL_NS = "metabase.premium-features.test-util"
        const val TEST_INITIALIZE_NS = "metabase.test.initialize"
        const val BRIDGE_NS = "metabase.compat.test-bridge"

        /** Named only as the registry key of the `defenterprise` entry; never required by this file. */
        const val LIBRARY_VALIDATION_NS = "metabase-enterprise.library.validation"

        // Vars.
        const val READ_CHECK_VAR = "read-check"
        const val WRITE_CHECK_VAR = "write-check"
        const val SELECT_ONE_VAR = "select-one"
        const val CAN_READ_VAR = "can-read?"
        const val CAN_WRITE_VAR = "can-write?"
        const val CHECK_ALLOWED_CONTENT_VAR = "check-allowed-content"
        const val CURRENT_USER_ID_VAR = "*current-user-id*"
        const val COUNT_VAR = "count"
        const val IN_TRANSACTION_VAR = "in-transaction?"
        const val SYNCHRONOUS_BATCH_UPDATES_VAR = "synchronous-batch-updates"
        const val HAS_FEATURE_VAR = "has-feature?"
        const val INITIALIZE_IF_NEEDED_VAR = "initialize-if-needed!"
        const val DO_WITH_PREMIUM_FEATURES_VAR = "do-with-premium-features"
        const val REGISTRY_VAR = "registry"

        /** The keyword namespace every Metabase model keyword sits in: `:model/Card` and friends. */
        const val MODEL_KEYWORD_NS = "model"

        /** The premium feature the enterprise content validation is gated on. */
        const val LIBRARY_FEATURE_NAME = "library"

        /** The premium feature `premium-features/log-enabled?` accepts; without it no view is recorded. */
        const val AUDIT_APP_FEATURE_NAME = "audit-app"

        /** The audit model Region 12b counts rows of. */
        const val VIEW_LOG_MODEL_NAME = "ViewLog"

        // Test users, as `test_bridge.clj` accepts them. `:lucky` is the matrix's no-access principal;
        // `:trashbird` is deliberately not used -- its user row is inactive, so no session for it can
        // resolve, and the bridge rejects it with that explanation.
        const val TEST_USER_RASTA = "rasta"
        const val TEST_USER_CROWBERTO = "crowberto"
        const val TEST_USER_LUCKY = "lucky"

        /** The one initialization step this harness needs; Liquibase creates the tables. */
        const val DB_INITIALIZATION_STEP = "db"

        // Keys of the fixture context map. String keys, because a Clojure map with String keys is what a
        // Kotlin caller can read directly.
        const val FIXTURE_KEY_TARGET_ID = "target-id"
        const val FIXTURE_KEY_COLLECTION_ID = "collection-id"
        const val FIXTURE_KEY_COLLECTION_TYPE = "collection-type"

        /** How much of an unexpected value to quote in a failure message. */
        const val MAX_DESCRIBED_LENGTH = 120
    }
}
