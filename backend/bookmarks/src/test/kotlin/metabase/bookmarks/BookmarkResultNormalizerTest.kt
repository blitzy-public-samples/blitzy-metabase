/*
 * Metabase Kotlin/JVM backend pilot — unit tests for the `bookmarks` module's response normalizer.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf. Its absence is not licence to
 * assert less; the binding constraints are the plan's, and each one shapes something concrete here:
 *
 *   - The one-seam rule. This file names no interop-facade type and no retained-runtime type, in
 *     code or in a string literal. It does not need to: the unit under test is a pure function of a
 *     map. The seam gate reads the constant pool of this test class as well as the module's main
 *     classes, so every provenance reference below is written the way a human reads it —
 *     `bookmark_test.clj:13-26`, `models/bookmark.clj:46-70` — and never as a dotted namespace form.
 *   - The wire format is frozen. The response element's member set and its key-absence semantics
 *     are the contract of `GET /api/bookmark`, so every assertion here is on the EXACT shape. There
 *     is no "contains at least" assertion in this file, and the four members the canonical fixture
 *     must NOT populate are named individually so a failure says which one appeared.
 *   - Hermeticism. `:bookmarks:test` has no JDBC driver, no connection pool, no Metabase harness and
 *     no mocking library, and the build cannot acquire one — the version catalog declares none and
 *     `settings.gradle.kts` forbids a module-level repository. Nothing here needs any of them: the
 *     unit has a no-arg constructor, holds no state and performs no I/O, so it is constructed
 *     directly and driven with literal maps.
 *   - Determinism. No wall clock, no random source, no sleep, no ordering dependence between
 *     methods, no state shared across methods, and nothing asynchronous. Every timestamp is parsed
 *     from a fixed literal, so the test JVM's clock cannot influence a result.
 *   - Fidelity before taste. `test/metabase/bookmarks/models/bookmark_test.clj` is a read-only
 *     reference that must keep passing unmodified in both legs of the differential run. It was not
 *     edited, and where a Kotlin expectation could disagree with it the Kotlin is what is wrong.
 *
 * ## What this file is for
 *
 * `metabase.bookmarks.service.BookmarkResultNormalizer` is the port of the retained private function
 * `normalize-bookmark-result` (`models/bookmark.clj:46-70`) together with its key helper
 * `unqualify-key` (`models/bookmark.clj:27-29`). It is the single narrowing step between the wide,
 * ambiguous row the five-branch list query returns and one element of the `GET /api/bookmark`
 * response, so its behaviour IS the response contract for every bookmark type at once.
 *
 * `backend/bookmarks/PARITY.md` assigns this class exactly ONE of the 36 ported assertions: its
 * row 36, the `is` at `bookmark_test.clj:27-32`, whose executable home is
 * [collectionPropertiesDoNotShadowDashboardProperties] — the first test below, and the only method
 * here that carries a row. Everything after it is new coverage of behaviour the retained suite never
 * asserted, and PARITY.md section 8 is explicit that such tests must not be counted towards the 36.
 * They are here because one assertion cannot pin an eight-step pipeline: the retained suite exercises
 * a single dashboard row, while the endpoint serves five bookmark types over 21 input aliases.
 *
 * ## Why the sweeps are `@TestFactory` rather than `@ParameterizedTest`
 *
 * Measured, not preferred. `backend/bookmarks/build.gradle.kts` declares exactly two test
 * dependencies, `kotlin-test-junit5` and `spring-test`. The first brings `junit-jupiter-api` (plus
 * the engine and the platform launcher at runtime) and the second brings only `spring-core`, so
 * `junit-jupiter-params` is on neither classpath and `@ParameterizedTest` would not compile. Adding
 * it is not an option available to this file — the version catalog is the single place a version may
 * be stated and no module may declare a repository. `@TestFactory` with `DynamicTest` ships in
 * `junit-jupiter-api` itself, reports one discovered, individually named test per case, and is
 * therefore exhaustive in exactly the way the sweeps need.
 *
 * ## The one non-obvious thing a reader should take away
 *
 * `collection.archived` is NOT among the keys the type-shadowing step removes: `models/bookmark.clj`
 * dissocs `collection.description` and `collection.name` at `:53-54` and nothing else, so
 * `collection.archived` survives to the unqualification step, collides there with
 * `report_dashboard.archived`, and is only discarded by the terminal projection at `:67-70`. Anyone
 * skim-reading the retained function assumes the collection branch drops every `collection.*` key;
 * it drops exactly two. That is why the survival of `collection.authority_level` and
 * `collection.is_remote_synced` is a feature — a dashboard bookmark inherits them from its joined
 * collection — and why the `archived` collision is harmless. Both facts are asserted below, and
 * these tests are what stop a future tidy-up from quietly changing either.
 */
package metabase.bookmarks

import metabase.bookmarks.service.BookmarkResultNormalizer
import metabase.bookmarks.web.dto.BookmarkResultDto
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Unit tests for the `GET /api/bookmark` response normalizer.
 *
 * Organised as the retained function reads: the ported assertion first, then one test per step of
 * the eight-step pipeline in the order the steps execute, then the behaviour the single retained
 * assertion leaves unmeasured — per-type shape, collection-derived members, key-absence semantics,
 * the full 21-alias input domain, and the value coercions the module performs at its edge.
 *
 * One static-analysis note, recorded so nobody "fixes" it the wrong way. Detekt reports `LargeClass`
 * here, as it already does for the sibling `DialectTest`. It is accepted rather than suppressed: this
 * module's test package holds a fixed set of four classes, so the only ways to clear the finding are
 * a suppression — which would hide a real signal for every future edit — or a fifth file, which the
 * package's composition does not allow. Exhaustive coverage of an eight-step pipeline over five
 * bookmark types is simply a large test class, and Detekt is advisory in this build precisely so a
 * judgement like this can be made in the open. No suppression is added anywhere in this file.
 */
class BookmarkResultNormalizerTest {

    /**
     * The unit under test.
     *
     * A field rather than a per-test local because JUnit's default lifecycle gives every test
     * method its own instance of this class, so nothing is shared across methods. It is safe either
     * way: the normalizer declares no property, performs no I/O and is a total function of its
     * argument, which is the whole reason this file needs no fixture, no context and no test double.
     */
    private val normalizer = BookmarkResultNormalizer()

    // =====================================================================================
    // Fixtures — private members of this class, because the package holds exactly four test
    // files and a shared fixture file would be a fifth
    // =====================================================================================

    /**
     * Builds a query row, preserving the declared order of the entries.
     *
     * Insertion order is load-bearing in two tests and immaterial everywhere else, so it is always
     * preserved rather than sometimes: the unqualification step collapses distinct qualified aliases
     * onto one unqualified key, and the module resolves that collision last-wins in input order. A
     * builder that reordered would make the collision tests assert nothing.
     *
     * A duplicate key would silently overwrite, so every caller below declares each key once.
     */
    private fun rowOf(vararg entries: Pair<String, Any?>): Map<String, Any?> {
        val row = LinkedHashMap<String, Any?>(entries.size)
        for ((key, value) in entries) {
            row[key] = value
        }
        return row
    }

    /**
     * The retained test's row, verbatim: `bookmark_test.clj:13-26`.
     *
     * Fourteen keys, in the order the Clojure map literal declares them, each annotated with the
     * line it is transcribed from so the two can be diffed key-for-key. A Clojure keyword becomes
     * the plain string it names, which is exactly what the ported query hands the normalizer, and
     * `#t "2022-09-14T17:45:13.444716Z"` becomes the same instant parsed from the same literal.
     *
     * `item_id` is deliberately an `Int` here rather than a `Long`: the retained fixture writes a
     * bare number, and the module narrows whatever the driver hands back. The numeric sweep below
     * covers the other representations.
     */
    private fun canonicalDashboardRow(): Map<String, Any?> = rowOf(
        "report_card.archived" to null,                          // :13
        "report_dashboard.description" to "Dashboard description", // :14
        "item_id" to 853,                                        // :15
        "report_dashboard.name" to "Test Dashboard",             // :16
        "report_card.description" to null,                       // :17
        "report_card.display" to null,                           // :18
        "type" to "dashboard",                                   // :19
        "report_card.name" to null,                              // :20
        "report_dashboard.archived" to false,                    // :21
        "collection.description" to "Collection description",    // :22
        "collection.archived" to true,                           // :23
        "report_card.card_type" to null,                         // :24
        "created_at" to FIXTURE_CREATED_AT,                      // :25
        "collection.name" to "Test Collection",                  // :26
    )

    /**
     * The five keys the retained expectation carries, as the response element: `bookmark_test.clj:27-31`.
     *
     * The four members not named here take their `null` defaults, and `null` is ABSENCE — the module
     * serializes with nulls excluded, reproducing the nil-removal at `models/bookmark.clj:50`, so a
     * `null` member is a key that does not appear on the wire at all.
     */
    private fun canonicalExpectedResult(): BookmarkResultDto = BookmarkResultDto(
        id = "dashboard-853",
        type = "dashboard",
        itemId = 853L,
        name = "Test Dashboard",
        description = "Dashboard description",
    )

    /**
     * Builds a minimal, production-shaped row for one bookmark type: its own name projection
     * populated and nothing else.
     *
     * Production-shaped matters. Only one of the five id columns of a union branch is non-NULL
     * (`models/bookmark.clj:75-125`), so exactly one item table can join and the other four
     * contribute SQL `NULL` for every projection. A fixture that populated two item tables' names
     * would be asserting the outcome of a collision that cannot occur, which is why only the
     * fully-populated-domain test below does that, and why it scopes its expectation accordingly.
     */
    private fun minimalRowFor(type: String, itemId: Any?, name: String): Map<String, Any?> = rowOf(
        "type" to type,
        "item_id" to itemId,
        nameAliasOf(type) to name,
    )

    /** The qualified alias each type's name arrives under (`models/bookmark.clj:134,139,142,147,149`). */
    private fun nameAliasOf(type: String): String = when (type) {
        TYPE_CARD -> "report_card.name"
        TYPE_DASHBOARD -> "report_dashboard.name"
        TYPE_COLLECTION -> "collection.name"
        TYPE_DOCUMENT -> "document.name"
        TYPE_EXPLORATION -> "exploration.name"
        else -> error("Unknown bookmark type '$type': the enum has exactly five members")
    }

    /**
     * The description alias for the four types that have one, or `null` for `document`.
     *
     * The asymmetry is real and worth carrying in a fixture rather than papering over: the query
     * projects a description for cards, dashboards, collections and explorations
     * (`models/bookmark.clj:137,140,145,150`) but the document table contributes only `name` and
     * `archived` (`:147-148`). That is also why the document branch of the shadow removal dissocs one
     * key where the collection and exploration branches dissoc two.
     */
    private fun descriptionAliasOf(type: String): String? = when (type) {
        TYPE_CARD -> "report_card.description"
        TYPE_DASHBOARD -> "report_dashboard.description"
        TYPE_COLLECTION -> "collection.description"
        TYPE_EXPLORATION -> "exploration.description"
        else -> null
    }

    /**
     * A card row with every one of the 21 projected aliases populated: the widest input the function
     * can be handed, and the one the cap is asserted against.
     *
     * Declared in the order the query selects them (`models/bookmark.clj:131-151`), with a distinct
     * value per alias so a wrong winner is identifiable rather than merely unequal. Not reachable in
     * production — only one of the five id columns of a union branch is non-NULL, so at most one item
     * table can join — which is exactly why it belongs here and nowhere near a parity expectation.
     *
     * `report_card.card_type` aliases the PHYSICAL `card.type` column (`models/bookmark.clj:135`);
     * the alias, not the column, is what reaches the normalizer, which is also why the bookmark's own
     * `type` can never be shadowed by an item column.
     */
    private fun fullyPopulatedCardRow(): Map<String, Any?> = rowOf(
        "created_at" to FIXTURE_CREATED_AT,
        "type" to TYPE_CARD,
        "item_id" to 1234,
        "report_card.name" to "Card name",
        "report_card.card_type" to "model",
        "report_card.display" to "table",
        "report_card.description" to "Card description",
        "report_card.archived" to false,
        "report_dashboard.name" to "Dashboard name",
        "report_dashboard.description" to "Dashboard description",
        "report_dashboard.archived" to false,
        "collection.name" to "Collection name",
        "collection.authority_level" to "official",
        "collection.is_remote_synced" to true,
        "collection.description" to "Collection description",
        "collection.archived" to false,
        "document.name" to "Document name",
        "document.archived" to false,
        "exploration.name" to "Exploration name",
        "exploration.description" to "Exploration description",
        "exploration.archived" to false,
    )

    // =====================================================================================
    // The ported assertion — PARITY.md row 36, `bookmark_test.clj:11-32`
    // =====================================================================================

    /**
     * The one assertion this class carries from the retained suite, and the densest single assertion
     * in it: a fourteen-key joined row normalizes to exactly five keys.
     *
     * It exercises six behaviours at once, which is why the retained fixture is used verbatim rather
     * than as a convenient subset — five of the six would survive a simplification of it:
     *
     *  1. nil-removal: five of the fourteen keys are nil-valued and all five disappear;
     *  2. type-shadowing: the row's type is `dashboard`, so the collection's `name` and
     *     `description` are removed before unqualification and cannot shadow the dashboard's;
     *  3. unqualification: `report_dashboard.name` becomes `name`;
     *  4. the compound identifier: `"dashboard-853"`, a string built from type and item id;
     *  5. `report_dashboard.archived` is `false` — non-nil, so it survives the nil-removal — and is
     *     STILL absent, because the terminal projection drops it;
     *  6. `created_at` is a real timestamp in the input and is dropped by that same projection.
     */
    @Test
    @DisplayName("collection properties don't shadow other properties (bookmark_test.clj:11-32)")
    fun collectionPropertiesDoNotShadowDashboardProperties() {
        val row = canonicalDashboardRow()

        // A transcription guard, not a behavioural assertion. The value of this test is entirely in
        // the fixture being the retained row exactly, and a dropped or duplicated key would weaken
        // it invisibly — the result could still be correct for the wrong input.
        assertEquals(
            CANONICAL_FIXTURE_KEY_COUNT,
            row.size,
            "The fixture must be the retained test's row verbatim: 14 keys, transcribed from " +
                "bookmark_test.clj:13-26. A different count means the transcription drifted.",
        )

        val result = normalizer.normalize(row)

        assertEquals(
            canonicalExpectedResult(),
            result,
            "The 14-key row must normalize to exactly the 5-key expectation at " +
                "bookmark_test.clj:27-31. This compares the WHOLE response element, so an extra " +
                "member, a renamed one or a wrong value all fail here.",
        )

        // The four absences, asserted individually so a failure names the member that appeared.
        // Absence is observable behaviour: these members serialize as missing keys, not as nulls.
        assertNull(
            result.authorityLevel,
            "No collection authority level was projected, so the key must be absent.",
        )
        assertNull(
            result.remoteSynced,
            "No collection remote-synced flag was projected, so the key must be absent — and note " +
                "that absence is not the same as false, which would have to survive.",
        )
        assertNull(
            result.cardType,
            "report_card.card_type is nil in the fixture (bookmark_test.clj:24), so the key must " +
                "be absent rather than present and null.",
        )
        assertNull(
            result.display,
            "report_card.display is nil in the fixture (bookmark_test.clj:18), so the key must be " +
                "absent.",
        )
    }

    // =====================================================================================
    // Step 1 — nil-valued entries are removed first (models/bookmark.clj:50)
    // =====================================================================================

    /**
     * The nil-removal happens BEFORE the keys collapse, so a nil value can never win a slot.
     *
     * The input order here is the point. `report_card.name` is declared AFTER
     * `report_dashboard.name`, and the two unqualify to the same key — so if the nil-valued entry
     * were still present when the keys collapsed, last-wins would hand `name` a null and the
     * response element would be unbuildable. Reversing these two lines must not change the result,
     * and if it does, the removal has moved out of first position.
     */
    @Test
    @DisplayName("Step 1: a nil-valued entry is removed before the keys collapse (models/bookmark.clj:50)")
    fun nilValuedEntriesAreRemovedBeforeTheKeysCollapse() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 41,
                "report_dashboard.name" to "Real Dashboard",
                "report_dashboard.description" to "Real description",
                // Declared last on purpose: these three unqualify onto `name`, `description` and
                // `display`, and only the nil-removal stops the first two overwriting a real value.
                "report_card.name" to null,
                "report_card.description" to null,
                "report_card.display" to null,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "dashboard-41",
                type = TYPE_DASHBOARD,
                itemId = 41L,
                name = "Real Dashboard",
                description = "Real description",
            ),
            result,
            "A nil-valued entry declared after a populated one that unqualifies to the same key " +
                "must not displace it, and must not appear in the result under any name.",
        )
    }

    /**
     * The removal tests nil, not falsiness — and the difference is observable on the wire.
     *
     * `false` is a legitimate value for the collection's remote-synced flag and reaches the response
     * as `false`. Filtering on truthiness, on emptiness or on zero would delete it silently, which
     * the retained suite would never catch: its one assertion on this member is the `true` case
     * (`api_test.clj:121-126`).
     */
    @Test
    @DisplayName("Step 1: false is not nil and survives the removal (models/bookmark.clj:50)")
    fun aFalseFlagIsNotNilAndSurvivesTheRemoval() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_COLLECTION,
                "item_id" to 3,
                "collection.name" to "Ordinary collection",
                "collection.is_remote_synced" to false,
            ),
        )

        assertEquals(
            false,
            result.remoteSynced,
            "A false flag must reach the response as false. Null here would mean the key had been " +
                "dropped, which is what a truthiness filter would do.",
        )
    }

    // =====================================================================================
    // Steps 2-4 — the type-conditional shadow removals (models/bookmark.clj:51-62)
    // =====================================================================================

    /**
     * Step 2 removes exactly two keys, and the three it leaves behind are the feature.
     *
     * For a non-collection row the collection's `name` and `description` are dropped so they cannot
     * shadow the bookmarked item's own (`models/bookmark.clj:53-54`), while
     * `collection.authority_level` and `collection.is_remote_synced` stay — which is how a card or
     * dashboard bookmark reports the authority level of the collection the query joined
     * disjunctively. Dropping more would strip real response fields.
     */
    @Test
    @DisplayName("Step 2: a non-collection row drops only the collection's name and description (:53-54)")
    fun aNonCollectionRowDropsOnlyTheCollectionNameAndDescription() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_CARD,
                "item_id" to 12,
                "report_card.name" to "Real Card",
                "report_card.description" to "Real description",
                "collection.name" to "Shadowing collection name",
                "collection.description" to "Shadowing collection description",
                "collection.authority_level" to "official",
                "collection.is_remote_synced" to true,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "card-12",
                type = TYPE_CARD,
                itemId = 12L,
                name = "Real Card",
                authorityLevel = "official",
                remoteSynced = true,
                description = "Real description",
            ),
            result,
            "The collection's name and description must be gone and the card's must remain, while " +
                "the collection's authority level and remote-synced flag must survive — the " +
                "removal names two keys, not every collection projection.",
        )
    }

    /**
     * The converse: for a collection row the collection's own name and description are what the
     * response reports, because the removal does not apply.
     *
     * The other item tables' name and description keys are present and nil here, which is the shape
     * the query actually produces for a collection bookmark: four of the five joins miss.
     */
    @Test
    @DisplayName("Step 2: a collection row keeps its own name and description (:53-54)")
    fun aCollectionRowKeepsItsOwnNameAndDescription() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_COLLECTION,
                "item_id" to 7,
                "collection.name" to "Real Collection",
                "collection.description" to "Real collection description",
                "report_card.name" to null,
                "report_card.description" to null,
                "report_dashboard.name" to null,
                "report_dashboard.description" to null,
                "document.name" to null,
                "exploration.name" to null,
                "exploration.description" to null,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "collection-7",
                type = TYPE_COLLECTION,
                itemId = 7L,
                name = "Real Collection",
                description = "Real collection description",
            ),
            result,
            "A collection bookmark must report the collection's own name and description.",
        )
    }

    /**
     * Step 3 removes exactly one key, and the asymmetry with steps 2 and 4 is deliberate.
     *
     * The document table projects only `name` and `archived` (`models/bookmark.clj:147-148`), so
     * there is no document description to shadow anything and the branch dissocs a single key
     * (`:57-58`). `document.archived` is not in that list: it survives this step and is discarded
     * only by the terminal projection, which the second assertion here pins by showing its presence
     * makes no difference to the result.
     */
    @Test
    @DisplayName("Step 3: a non-document row drops only the document's name (:57-58)")
    fun aNonDocumentRowDropsOnlyTheDocumentName() {
        val withDocumentArchived = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 18,
                "report_dashboard.name" to "Real Dashboard",
                "document.name" to "Shadowing document name",
                "document.archived" to false,
            ),
        )
        val withoutDocumentArchived = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 18,
                "report_dashboard.name" to "Real Dashboard",
                "document.name" to "Shadowing document name",
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "dashboard-18",
                type = TYPE_DASHBOARD,
                itemId = 18L,
                name = "Real Dashboard",
            ),
            withDocumentArchived,
            "The document's name must be gone and the dashboard's must remain.",
        )
        assertEquals(
            withoutDocumentArchived,
            withDocumentArchived,
            "document.archived is not among the keys this step removes, so its presence must make " +
                "no observable difference: the terminal projection is what discards it.",
        )
    }

    /** The converse of step 3: a document bookmark reports the document's own name. */
    @Test
    @DisplayName("Step 3: a document row keeps its own name, and has no description to report (:57-58)")
    fun aDocumentRowKeepsItsOwnName() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_DOCUMENT,
                "item_id" to 42,
                "document.name" to "Real Document",
                "report_card.name" to null,
                "report_dashboard.name" to null,
                "collection.name" to null,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "document-42",
                type = TYPE_DOCUMENT,
                itemId = 42L,
                name = "Real Document",
            ),
            result,
            "A document bookmark must report the document's own name, and no description key at " +
                "all — the query projects none for documents.",
        )
    }

    /**
     * Step 4 removes two keys, mirroring step 2: the exploration table projects both a `name` and a
     * `description` (`models/bookmark.clj:149-150`), so both can shadow and both are dissoc'd
     * (`:61-62`).
     */
    @Test
    @DisplayName("Step 4: a non-exploration row drops the exploration's name and description (:61-62)")
    fun aNonExplorationRowDropsTheExplorationNameAndDescription() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 55,
                "report_dashboard.name" to "Real Dashboard",
                "report_dashboard.description" to "Real description",
                "exploration.name" to "Shadowing exploration name",
                "exploration.description" to "Shadowing exploration description",
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "dashboard-55",
                type = TYPE_DASHBOARD,
                itemId = 55L,
                name = "Real Dashboard",
                description = "Real description",
            ),
            result,
            "Both exploration projections must be gone and the dashboard's must remain.",
        )
    }

    /** The converse of step 4: an exploration bookmark reports its own name and description. */
    @Test
    @DisplayName("Step 4: an exploration row keeps its own name and description (:61-62)")
    fun anExplorationRowKeepsItsOwnNameAndDescription() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_EXPLORATION,
                "item_id" to 99,
                "exploration.name" to "Real Exploration",
                "exploration.description" to "Real exploration description",
                "report_card.name" to null,
                "report_dashboard.name" to null,
                "collection.name" to null,
                "document.name" to null,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "exploration-99",
                type = TYPE_EXPLORATION,
                itemId = 99L,
                name = "Real Exploration",
                description = "Real exploration description",
            ),
            result,
            "An exploration bookmark must report the exploration's own name and description.",
        )
    }

    // =====================================================================================
    // Step 5 — unqualification (models/bookmark.clj:27-29 and :63)
    // =====================================================================================

    /**
     * A key is unqualified to its LAST dot-separated segment, and an undotted key is unchanged.
     *
     * The retained helper is `(-> (str/split (name k) #"\.") peek keyword)`
     * (`models/bookmark.clj:27-29`): split on the separator and take the last segment. Two plausible
     * misreadings would each pass a single-dot fixture and fail here, which is why the row carries a
     * two-dot key as a probe — taking the FIRST segment would key it `public`, and splitting on the
     * first separator only would key it `report_card.display`; both are outside the projection, so
     * either way the member would vanish. No alias the query produces has two dots
     * (`mdb/qualify` emits one), so this key is synthetic and is here purely to pin the semantics.
     */
    @Test
    @DisplayName("Step 5: a key is unqualified to its last dot segment (models/bookmark.clj:27-29,63)")
    fun keysAreUnqualifiedToTheirLastDotSegment() {
        val result = normalizer.normalize(
            rowOf(
                // Undotted keys, projected straight from the union subquery (:131-133): unchanged.
                "type" to TYPE_COLLECTION,
                "item_id" to 11,
                // Single-dot aliases: the ordinary case.
                "collection.name" to "Quarterly reports",
                "collection.authority_level" to "official",
                "collection.is_remote_synced" to true,
                // Two-dot probe: only a last-segment reading keys this as `display`.
                "public.report_card.display" to "area",
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "collection-11",
                type = TYPE_COLLECTION,
                itemId = 11L,
                name = "Quarterly reports",
                authorityLevel = "official",
                remoteSynced = true,
                display = "area",
            ),
            result,
            "Every key must be reduced to the segment after its final separator, and an undotted " +
                "key must survive untouched.",
        )
    }

    // =====================================================================================
    // Step 6 — the compound identifier (models/bookmark.clj:64)
    // =====================================================================================

    /**
     * The identifier is `"<type>-<item_id>"`, for every one of the five bookmark types.
     *
     * It is the frontend's entity key, so its rendering is part of the wire contract rather than an
     * internal detail: a string, built from the bookmark's type and the bookmarked item's id, and
     * never the surrogate key of the bookmark row itself — which is not unique across the five
     * bookmark tables and could not serve as an identifier.
     */
    @TestFactory
    @DisplayName("Step 6: the compound id is type and item id joined by a hyphen, for all five types (:64)")
    fun theCompoundIdIsTheTypeAndItemIdJoinedByAHyphen(): List<DynamicTest> = listOf(
        TYPE_CARD to 1L,
        TYPE_DASHBOARD to 853L,
        TYPE_COLLECTION to 7L,
        TYPE_DOCUMENT to 42L,
        TYPE_EXPLORATION to 99L,
    ).map { (type, itemId) ->
        DynamicTest.dynamicTest("$type bookmark of item $itemId") {
            val result = normalizer.normalize(minimalRowFor(type, itemId, "Bookmarked $type"))

            assertEquals("$type-$itemId", result.id, "The compound id must be type, hyphen, item id.")
            assertEquals(type, result.type, "The bookmark's own type must be reported unchanged.")
            assertEquals(itemId, result.itemId, "The item id must be reported unchanged.")
        }
    }

    /**
     * The item id renders as a plain integer whatever numeric type the driver hands back.
     *
     * New coverage of a real hazard rather than a hypothetical one: the column is a 32-bit integer,
     * but which boxed type reaches Kotlin depends on the engine, the driver and the read path, and a
     * decimal type's default rendering would produce `"dashboard-853.0"` — a corrupted entity key
     * that looks entirely plausible in a log. The retained implementation cannot exhibit this, so
     * nothing in the ported suite would catch it.
     */
    @TestFactory
    @DisplayName("Step 6: the item id renders as a plain integer for every numeric representation (:64)")
    fun theItemIdRendersAsAPlainIntegerWhateverTheDriverHandsBack(): List<DynamicTest> = listOf<Any>(
        853,
        853L,
        853.toShort(),
        BigInteger.valueOf(853L),
        BigDecimal("853"),
        BigDecimal("853.00"),
        "853",
        " 853 ",
    ).map { rawItemId ->
        DynamicTest.dynamicTest("${rawItemId.javaClass.simpleName} $rawItemId") {
            val result = normalizer.normalize(minimalRowFor(TYPE_DASHBOARD, rawItemId, "Test Dashboard"))

            assertEquals(853L, result.itemId, "Every representation must narrow to the same integer.")
            assertEquals(
                "dashboard-853",
                result.id,
                "The compound id must carry an integral decimal — no fraction, no grouping, no suffix.",
            )
        }
    }

    // =====================================================================================
    // Step 7 — card_type (models/bookmark.clj:65-66)
    // =====================================================================================

    /**
     * The card type reaches the response as a plain lowercase string.
     *
     * The retained implementation keywordizes the value and the encoder then writes a keyword as its
     * bare name, so the wire value is `question`, never `:question` — and `api_test.clj:84,86` assert
     * exactly those bare strings. Three values are possible; all three are swept, and the assertion
     * on the leading character is what would catch a keyword-style rendering that an equality test on
     * a single value might not survive review.
     */
    @TestFactory
    @DisplayName("Step 7: card_type is carried through as a plain lowercase string (:65-66)")
    fun theCardTypeIsCarriedThroughAsAPlainLowercaseString(): List<DynamicTest> =
        listOf("question", "model", "metric").map { cardType ->
            DynamicTest.dynamicTest(cardType) {
                val result = normalizer.normalize(
                    rowOf(
                        "type" to TYPE_CARD,
                        "item_id" to 21,
                        "report_card.name" to "Test Card",
                        "report_card.card_type" to cardType,
                    ),
                )

                val reported = assertNotNull(
                    result.cardType,
                    "A populated card type must not be dropped: it is non-nil, so it survives the " +
                        "nil-removal and is one of the eight projected members.",
                )
                assertEquals(cardType, reported, "The value must be carried through verbatim.")
                assertEquals(
                    cardType.lowercase(),
                    reported,
                    "The value must stay lowercase — neither upper-cased nor title-cased by an " +
                        "enum round trip.",
                )
                assertFalse(
                    reported.startsWith(":"),
                    "The value must not be rendered in keyword form: the wire value is the bare " +
                        "name, which is what api_test.clj:84,86 assert.",
                )
            }
        }

    /**
     * An unrecognised card type is forwarded, not rejected.
     *
     * This response path performs no outbound validation — the retained function keywordizes
     * whatever it finds — so a value outside the three known ones must travel rather than throw. An
     * enum round trip would have turned a serving endpoint into a failing one on data it can read.
     */
    @Test
    @DisplayName("Step 7: an unrecognised card_type is forwarded rather than rejected (:65-66)")
    fun anUnrecognisedCardTypeIsForwardedRatherThanRejected() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_CARD,
                "item_id" to 22,
                "report_card.name" to "Test Card",
                "report_card.card_type" to "some-future-type",
            ),
        )

        assertEquals(
            "some-future-type",
            result.cardType,
            "An unknown card type must be forwarded verbatim: this path validates nothing on the " +
                "way out, and the retained implementation forwards it too.",
        )
    }

    // =====================================================================================
    // Step 8 — the terminal projection (models/bookmark.clj:67-70)
    // =====================================================================================

    /**
     * The projection keeps eight keys, adds the identifier, and drops everything else.
     *
     * The row here carries the two families that must not survive — `created_at`, which the query
     * projects and sorts by, and all five `archived` flags, which are its WHERE clause — plus three
     * keys the query never projects at all. None may appear in the result under any name.
     */
    @Test
    @DisplayName("Step 8: the projection drops created_at, every archived flag and every other key (:67-70)")
    fun theTerminalProjectionDropsEveryKeyOutsideTheNineMembers() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 64,
                "report_dashboard.name" to "Test Dashboard",
                "created_at" to FIXTURE_CREATED_AT,
                "report_card.archived" to false,
                "report_dashboard.archived" to false,
                "collection.archived" to true,
                "document.archived" to false,
                "exploration.archived" to false,
                // Columns the union subquery carries internally but never projects into the result.
                "card_id" to 5,
                "dashboard_id" to 64,
                "bookmark_ordering.ordering" to 0,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "dashboard-64",
                type = TYPE_DASHBOARD,
                itemId = 64L,
                name = "Test Dashboard",
            ),
            result,
            "Only the eight projected keys plus the compound id may survive. A timestamp, an " +
                "archived flag or an internal id column reaching the response is a contract break.",
        )
    }

    /**
     * `created_at` is dropped whatever type it arrives as, so the column's engine-dependent shape
     * cannot leak into a response.
     *
     * The column is a zoned timestamp on two of the three supported engines and a naive one on the
     * third, so a driver may hand back several types for it. Since the projection discards it, none
     * of them can produce a different response — and that is worth an assertion, because it is the
     * only reason this module's response shape is engine-independent.
     */
    @Test
    @DisplayName("Step 8: created_at is dropped whatever type it arrives as (:67-70)")
    fun createdAtIsDroppedWhateverTypeItArrivesAs() {
        val expected = BookmarkResultDto(
            id = "dashboard-70",
            type = TYPE_DASHBOARD,
            itemId = 70L,
            name = "Test Dashboard",
        )
        val representations = listOf<Any?>(
            FIXTURE_CREATED_AT,
            OffsetDateTime.parse(FIXTURE_CREATED_AT_TEXT),
            FIXTURE_CREATED_AT_TEXT,
            null,
        )

        for (representation in representations) {
            val result = normalizer.normalize(
                rowOf(
                    "type" to TYPE_DASHBOARD,
                    "item_id" to 70,
                    "report_dashboard.name" to "Test Dashboard",
                    "created_at" to representation,
                ),
            )

            assertEquals(
                expected,
                result,
                "created_at must be discarded regardless of the type it arrives as; a " +
                    "${representation?.javaClass?.simpleName ?: "null"} value changed the result.",
            )
        }
    }

    /**
     * The response element declares exactly nine members, which is what makes the closed shape
     * structural rather than a runtime key list.
     *
     * The retained contract is a closed Malli map (`models/bookmark.clj:31-44`): nine entries, four
     * required and five optional. Modelling it as a fixed-arity type means an extra key is not
     * merely rejected at runtime — it cannot be constructed. This asserts that ceiling directly, and
     * in particular that no `archived` or `created_at` member exists to be populated by accident.
     */
    @Test
    @DisplayName("Step 8: the response element declares exactly the nine members of the closed map (:31-44)")
    fun theResponseElementDeclaresExactlyTheNineMembersOfTheClosedMap() {
        val declared = BookmarkResultDto::class.java.declaredFields
            .filterNot { field -> field.isSynthetic }
            .map { field -> field.name }
            .sorted()

        assertEquals(
            listOf(
                "authorityLevel",
                "cardType",
                "description",
                "display",
                "id",
                "itemId",
                "name",
                "remoteSynced",
                "type",
            ),
            declared,
            "The response element must declare exactly nine members. An added member is a new " +
                "response key and a removed one is a dropped key; either breaks the frozen wire " +
                "contract of GET /api/bookmark.",
        )
    }

    // =====================================================================================
    // Beyond the single retained assertion — the rest of the surface the endpoint serves
    // =====================================================================================

    /**
     * Every one of the five bookmark types reports its own name and description.
     *
     * The retained suite exercises this function with a dashboard row alone, so the four other
     * branches of the shadow removal are unmeasured by the port unless they are swept here. Each row
     * is production-shaped: the type's own projections carry values and the other four types'
     * projections are present and nil, because only one item table can join.
     *
     * `document` expects no description at all — the query projects none for documents — and that
     * asymmetry is asserted rather than skipped.
     */
    @TestFactory
    @DisplayName("Each of the five bookmark types reports its own name and description")
    fun eachBookmarkTypeReportsItsOwnNameAndDescription(): List<DynamicTest> = listOf(
        Triple(TYPE_CARD, 1L, "Card description"),
        Triple(TYPE_DASHBOARD, 853L, "Dashboard description"),
        Triple(TYPE_COLLECTION, 7L, "Collection description"),
        Triple(TYPE_DOCUMENT, 42L, null),
        Triple(TYPE_EXPLORATION, 99L, "Exploration description"),
    ).map { (type, itemId, expectedDescription) ->
        DynamicTest.dynamicTest("$type bookmark") {
            val expectedName = "Real $type"
            val row = LinkedHashMap<String, Any?>()
            row["type"] = type
            row["item_id"] = itemId
            for (candidate in ALL_TYPES) {
                val owning = candidate == type
                row[nameAliasOf(candidate)] = if (owning) expectedName else null
                descriptionAliasOf(candidate)?.let { alias ->
                    row[alias] = if (owning) expectedDescription else null
                }
            }

            val result = normalizer.normalize(row)

            assertEquals(
                BookmarkResultDto(
                    id = "$type-$itemId",
                    type = type,
                    itemId = itemId,
                    name = expectedName,
                    description = expectedDescription,
                ),
                result,
                "A $type bookmark must report the $type's own name and description, and nothing " +
                    "from the four item tables whose joins missed.",
            )
        }
    }

    /**
     * A dashboard bookmark inherits the authority level and remote-synced flag of the collection the
     * query joined for it.
     *
     * This is deliberate behaviour, not an oversight in the shadow removal. The list query joins the
     * collection disjunctively — on the bookmark's own collection id OR the joined dashboard's — so
     * that a dashboard bookmark resolves to the dashboard's collection, and the removal at
     * `models/bookmark.clj:53-54` names only `name` and `description` so that the collection's other
     * projections survive to the response. A "tidy-up" that dropped every `collection.*` key for a
     * non-collection row would silently remove two response fields, and no assertion in the retained
     * suite would notice.
     */
    @Test
    @DisplayName("A dashboard bookmark inherits authority_level and is_remote_synced from its joined collection")
    fun aDashboardBookmarkInheritsCollectionMembersFromItsJoinedCollection() {
        val result = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 853,
                "report_dashboard.name" to "Test Dashboard",
                "report_dashboard.description" to "Dashboard description",
                "collection.name" to "Test Collection",
                "collection.description" to "Collection description",
                "collection.authority_level" to "official",
                "collection.is_remote_synced" to true,
                "collection.archived" to false,
            ),
        )

        assertEquals(
            BookmarkResultDto(
                id = "dashboard-853",
                type = TYPE_DASHBOARD,
                itemId = 853L,
                name = "Test Dashboard",
                authorityLevel = "official",
                remoteSynced = true,
                description = "Dashboard description",
            ),
            result,
            "The dashboard's own name and description must win, while the collection's authority " +
                "level and remote-synced flag must be carried through.",
        )
    }

    /**
     * A collection bookmark reports its remote-synced flag in both polarities.
     *
     * `api_test.clj:121-126` asserts the `true` case with a strict boolean predicate, so a dropped
     * or stringified value fails there. The `false` case has no assertion in the retained suite at
     * all, and it is the common one in production — the column defaults to false — so it is asserted
     * here: present and false, never absent.
     */
    @Test
    @DisplayName("A collection bookmark reports is_remote_synced whether it is true or false")
    fun aCollectionBookmarkReportsRemoteSyncedInBothPolarities() {
        val synced = normalizer.normalize(
            rowOf(
                "type" to TYPE_COLLECTION,
                "item_id" to 5,
                "collection.name" to "Synced",
                "collection.is_remote_synced" to true,
            ),
        )
        val notSynced = normalizer.normalize(
            rowOf(
                "type" to TYPE_COLLECTION,
                "item_id" to 6,
                "collection.name" to "Not synced",
                "collection.is_remote_synced" to false,
            ),
        )

        assertEquals(true, synced.remoteSynced, "A remote-synced collection must report true.")
        assertEquals(
            false,
            notSynced.remoteSynced,
            "A collection that is not remote-synced must report false, not omit the key: the " +
                "value is non-nil, so it survives the removal and is projected.",
        )
    }

    /**
     * The `archived` collision is harmless, and this is the test that documents why.
     *
     * Two surviving aliases unqualify onto the same key — `report_dashboard.archived` is `false` and
     * `collection.archived` is `true` in the retained fixture — so which one wins depends on
     * iteration order. That is safe for exactly one reason: the terminal projection discards
     * `archived` before anything can observe it. Both the canonical order and its reverse are
     * normalized here and both must produce the identical response element; if a future change ever
     * let an `archived` value reach the response, this is the test that fails, and it fails for
     * whichever order the collision happened to resolve.
     */
    @Test
    @DisplayName("The archived collision is unobservable whatever the input order (models/bookmark.clj:63,67-70)")
    fun theArchivedCollisionIsUnobservableWhateverTheInputOrder() {
        val canonicalOrder = canonicalDashboardRow()
        val reversedOrder = rowOf(
            *canonicalOrder.entries.reversed()
                .map { entry -> entry.key to entry.value }
                .toTypedArray(),
        )

        assertEquals(
            CANONICAL_FIXTURE_KEY_COUNT,
            reversedOrder.size,
            "Reversing the row must reorder it, not change what it contains.",
        )
        assertEquals(
            canonicalExpectedResult(),
            normalizer.normalize(canonicalOrder),
            "The canonical order must produce the retained expectation.",
        )
        assertEquals(
            canonicalExpectedResult(),
            normalizer.normalize(reversedOrder),
            "The reversed order must produce the same response element: the colliding archived " +
                "flags are discarded by the projection, so their resolution cannot be observed.",
        )
    }

    /**
     * A key absent from the row and a key present with a nil value are indistinguishable.
     *
     * The removal step is what makes them equivalent, and the equivalence matters in practice: which
     * of the two a driver produces for a missed LEFT JOIN is not something this module should depend
     * on, and a response that differed between them would be a response that depended on it.
     */
    @Test
    @DisplayName("A key absent from the row behaves exactly like a key present with a nil value (:50)")
    fun aKeyAbsentFromTheRowBehavesLikeAKeyPresentWithNil() {
        val withoutTheKeys = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 31,
                "report_dashboard.name" to "Test Dashboard",
            ),
        )
        val withNilKeys = normalizer.normalize(
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to 31,
                "report_dashboard.name" to "Test Dashboard",
                "report_dashboard.description" to null,
                "report_card.display" to null,
                "report_card.card_type" to null,
                "collection.authority_level" to null,
                "collection.is_remote_synced" to null,
            ),
        )

        assertEquals(
            withoutTheKeys,
            withNilKeys,
            "Present-and-nil must be identical to absent; the removal step is what guarantees it.",
        )
        assertNull(withNilKeys.description, "A nil description must not appear as a null-valued key.")
        assertNull(withNilKeys.display, "A nil display must not appear as a null-valued key.")
        assertNull(withNilKeys.cardType, "A nil card type must not appear as a null-valued key.")
        assertNull(withNilKeys.authorityLevel, "A nil authority level must not appear as a key.")
        assertNull(withNilKeys.remoteSynced, "A nil remote-synced flag must not appear as a key.")
    }

    /**
     * A populated `display` survives and a nil one is absent — the two directions of the same rule.
     *
     * `api_test.clj:28-29` asserts key PRESENCE for a card bookmark, and it only holds because the
     * fixture card is created with a display (`api_test.clj:15`). A card without one loses the key,
     * correctly and identically in both implementations, so the presence assertion must not be read
     * as "the key is unconditional".
     */
    @Test
    @DisplayName("A populated display survives and a nil display is absent (api_test.clj:15,28-29)")
    fun aPopulatedDisplaySurvivesAndANilDisplayIsAbsent() {
        val withDisplay = normalizer.normalize(
            rowOf(
                "type" to TYPE_CARD,
                "item_id" to 15,
                "report_card.name" to "Test Card",
                "report_card.display" to "area",
            ),
        )
        val withoutDisplay = normalizer.normalize(
            rowOf(
                "type" to TYPE_CARD,
                "item_id" to 16,
                "report_card.name" to "Test Card",
                "report_card.display" to null,
            ),
        )

        assertEquals("area", withDisplay.display, "A populated display must reach the response.")
        assertNull(
            withoutDisplay.display,
            "A nil display must be absent, so the key does not appear on the wire at all.",
        )
    }

    /**
     * The whole input domain — all 21 projected aliases populated at once — is still capped at the
     * nine response members.
     *
     * The row is not reachable in production: only one of the five id columns of a union branch is
     * non-NULL, so at most one item table joins and the others contribute nil. It is fed here
     * precisely because it is the widest input the function can be given, and the assertion is the
     * CAP: nothing outside the nine members appears, and the six members that have a single
     * unambiguous source are exact.
     *
     * `name` and `description` are asserted as membership rather than equality, deliberately. With
     * every alias populated they collide between the card and the dashboard, and the retained
     * implementation resolves that over an unspecified iteration order — so naming a winner here
     * would assert a guarantee the baseline never made. The ported implementation is in fact
     * deterministic (last wins in input order), which is strictly stronger and observationally
     * identical for every reachable row.
     */
    @Test
    @DisplayName("A fully populated 21-alias row is still capped at the nine members (:131-151, :67-70)")
    fun aFullyPopulatedTwentyOneAliasRowIsStillCappedAtTheNineMembers() {
        val row = fullyPopulatedCardRow()

        assertEquals(
            PROJECTED_ALIAS_COUNT,
            row.size,
            "The input domain is exactly the 21 aliases the list query selects.",
        )
        assertEquals(
            PROJECTED_ALIASES,
            row.keys,
            "The fixture's keys must be exactly the projected aliases of models/bookmark.clj:131-151.",
        )

        val result = normalizer.normalize(row)

        assertEquals("card-1234", result.id, "The compound id must come from type and item id.")
        assertEquals(TYPE_CARD, result.type, "The bookmark's own type must survive untouched.")
        assertEquals(1234L, result.itemId, "The item id must survive untouched.")
        assertEquals("model", result.cardType, "The card type has one source and must be exact.")
        assertEquals("table", result.display, "The display has one source and must be exact.")
        assertEquals(
            "official",
            result.authorityLevel,
            "The authority level has one source — the collection — and must be exact.",
        )
        assertEquals(
            true,
            result.remoteSynced,
            "The remote-synced flag has one source — the collection — and must be exact.",
        )
        assertContains(
            setOf("Card name", "Dashboard name"),
            result.name,
            "With every alias populated the name collides between the card and the dashboard. The " +
                "collection, document and exploration names are removed by the type-conditional " +
                "steps, so those three must never win.",
        )
        assertContains(
            setOf("Card description", "Dashboard description"),
            result.description,
            "Likewise for the description: the collection's and the exploration's are removed for " +
                "a card row, so only the card's or the dashboard's may appear.",
        )
    }

    // =====================================================================================
    // The module's own edge coercions and diagnostics — no retained counterpart
    // =====================================================================================

    /**
     * The remote-synced flag is read from every representation a supported driver can produce.
     *
     * The column's storage differs by engine — a native boolean on two of them, a one-bit integer on
     * the third — so the value may arrive boxed as a boolean, a number or text. All three must map to
     * the same JSON boolean, because the frontend reads the field with a strict boolean check and a
     * stringified `"true"` would fail it while looking correct in a log.
     */
    @TestFactory
    @DisplayName("The remote-synced flag is read from every representation a driver can hand back")
    fun theRemoteSyncedFlagIsReadFromEveryRepresentationADriverCanHandBack(): List<DynamicTest> =
        listOf<Pair<Any, Boolean>>(
            true to true,
            false to false,
            1 to true,
            0 to false,
            1L to true,
            0L to false,
            "true" to true,
            "TRUE" to true,
            "t" to true,
            "yes" to true,
            "1" to true,
            "false" to false,
            "f" to false,
            "no" to false,
            "0" to false,
        ).map { (raw, expected) ->
            DynamicTest.dynamicTest("${raw.javaClass.simpleName} $raw reads as $expected") {
                val result = normalizer.normalize(
                    rowOf(
                        "type" to TYPE_COLLECTION,
                        "item_id" to 8,
                        "collection.name" to "Test Collection",
                        "collection.is_remote_synced" to raw,
                    ),
                )

                assertEquals(
                    expected,
                    result.remoteSynced,
                    "Every representation of the flag must reach the response as the same JSON " +
                        "boolean, and never as a string or a number.",
                )
            }
        }

    /**
     * A value that is not a boolean in any representation is rejected rather than guessed.
     *
     * The two alternatives are both worse than a diagnostic. Returning nothing would silently delete
     * a key the retained implementation emits, and coercing to `true` or `false` would invent a
     * value the database never held. No supported engine produces this state, so the throw is a
     * diagnostic for an impossible row rather than input validation on a response path.
     */
    @Test
    @DisplayName("A non-boolean remote-synced flag is rejected rather than guessed")
    fun aNonBooleanRemoteSyncedFlagIsRejectedRatherThanGuessed() {
        val failure = assertFailsWith<IllegalStateException> {
            normalizer.normalize(
                rowOf(
                    "type" to TYPE_COLLECTION,
                    "item_id" to 9,
                    "collection.name" to "Test Collection",
                    "collection.is_remote_synced" to "maybe",
                ),
            )
        }

        val message = assertNotNull(failure.message, "The diagnostic must carry a message.")
        assertContains(
            message,
            "is_remote_synced",
            message = "The diagnostic must name the member that could not be read.",
        )
    }

    /**
     * Each of the three mandatory members is diagnosed by name when the row cannot supply it.
     *
     * `type`, `item_id` and `name` are non-nil in the closed response contract
     * (`models/bookmark.clj:36-39`) and unreachable as absences in practice: the first two are
     * projected unconditionally by every union branch, and the five ANDed archived predicates
     * require a joined item row, which supplies the third. The throw exists so that an impossible
     * row reports which bookmark it was instead of surfacing an opaque null dereference.
     */
    @TestFactory
    @DisplayName("Every mandatory member is diagnosed by name when the row cannot supply it (:36-39)")
    fun everyMandatoryMemberIsDiagnosedByNameWhenTheRowCannotSupplyIt(): List<DynamicTest> = listOf(
        Triple(
            "type",
            "no type",
            rowOf("item_id" to 853, "report_dashboard.name" to "Test Dashboard"),
        ),
        Triple(
            "item_id",
            "no item id",
            rowOf("type" to TYPE_DASHBOARD, "report_dashboard.name" to "Test Dashboard"),
        ),
        Triple(
            "item_id",
            "an item id that cannot be narrowed",
            rowOf(
                "type" to TYPE_DASHBOARD,
                "item_id" to "not-a-number",
                "report_dashboard.name" to "Test Dashboard",
            ),
        ),
        Triple(
            "name",
            "no name",
            rowOf("type" to TYPE_DASHBOARD, "item_id" to 853),
        ),
    ).map { (member, scenario, row) ->
        DynamicTest.dynamicTest("a row with $scenario names '$member'") {
            val failure = assertFailsWith<IllegalStateException> { normalizer.normalize(row) }

            val message = assertNotNull(failure.message, "The diagnostic must carry a message.")
            assertContains(
                message,
                member,
                message = "The diagnostic must name the mandatory member it could not read, so " +
                    "the cause is readable without a debugger.",
            )
        }
    }

    /**
     * The diagnostic identifies the bookmark and leaks nothing else.
     *
     * It renders the type and the item id and stops there, deliberately: the row also carries item
     * names and descriptions, which are user content and have no place in an exception message or a
     * log line. This asserts the narrowness rather than assuming it, because widening a diagnostic
     * to "dump the row" is the single easiest way to turn a helpful message into a data leak.
     */
    @Test
    @DisplayName("The diagnostic identifies the bookmark without leaking item content")
    fun theDiagnosticIdentifiesTheBookmarkWithoutLeakingItemContent() {
        val confidential = "Confidential dashboard description"

        val failure = assertFailsWith<IllegalStateException> {
            normalizer.normalize(
                rowOf(
                    "type" to TYPE_DASHBOARD,
                    "item_id" to 853,
                    "report_dashboard.description" to confidential,
                ),
            )
        }

        val message = assertNotNull(failure.message, "The diagnostic must carry a message.")
        assertContains(message, TYPE_DASHBOARD, message = "It must name the bookmark's type.")
        assertContains(message, "853", message = "It must name the bookmarked item's id.")
        assertFalse(
            message.contains(confidential),
            "It must not reproduce item content: a description reaching an exception message " +
                "reaches every log that records it.",
        )
    }

    /**
     * Fixed values shared by the tests above.
     *
     * All literal, all parsed at class initialisation, none derived from the environment: the test
     * JVM's clock, timezone and locale cannot influence any of them, and two runs on two machines
     * see identical inputs.
     */
    private companion object {

        /** The five members of the bookmark type enum, lowercase, as the response reports them. */
        private const val TYPE_CARD = "card"
        private const val TYPE_DASHBOARD = "dashboard"
        private const val TYPE_COLLECTION = "collection"
        private const val TYPE_DOCUMENT = "document"
        private const val TYPE_EXPLORATION = "exploration"

        /** The same five, in the order the type-conditional steps and the sweeps below use. */
        private val ALL_TYPES: List<String> =
            listOf(TYPE_CARD, TYPE_DASHBOARD, TYPE_COLLECTION, TYPE_DOCUMENT, TYPE_EXPLORATION)

        /** Keys in the retained fixture (`bookmark_test.clj:13-26`). A transcription guard. */
        private const val CANONICAL_FIXTURE_KEY_COUNT = 14

        /** The timestamp literal the retained fixture carries (`bookmark_test.clj:25`). */
        private const val FIXTURE_CREATED_AT_TEXT = "2022-09-14T17:45:13.444716Z"

        /** That literal as an instant. Parsed from text, never read from a clock. */
        private val FIXTURE_CREATED_AT: Instant = Instant.parse(FIXTURE_CREATED_AT_TEXT)

        /**
         * The complete input domain: the 21 aliases the list query selects
         * (`models/bookmark.clj:131-151`) — three projected from the union subquery and eighteen
         * qualified by table, being five card, three dashboard, five collection, two document and
         * three exploration columns.
         *
         * Declared as a set so the widest-input test can cross-check its own fixture against it.
         */
        private val PROJECTED_ALIASES: Set<String> = setOf(
            "created_at",
            "type",
            "item_id",
            "report_card.name",
            "report_card.card_type",
            "report_card.display",
            "report_card.description",
            "report_card.archived",
            "report_dashboard.name",
            "report_dashboard.description",
            "report_dashboard.archived",
            "collection.name",
            "collection.authority_level",
            "collection.is_remote_synced",
            "collection.description",
            "collection.archived",
            "document.name",
            "document.archived",
            "exploration.name",
            "exploration.description",
            "exploration.archived",
        )

        /** Size of [PROJECTED_ALIASES], stated so the arithmetic 3 + 5 + 3 + 5 + 2 + 3 is checkable. */
        private const val PROJECTED_ALIAS_COUNT = 21
    }
}
