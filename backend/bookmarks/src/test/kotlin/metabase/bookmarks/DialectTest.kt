/*
 * Metabase Kotlin/JVM backend pilot — unit tests for the `bookmarks` module's engine strategy.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf. The binding constraints are
 * the plan's, and each one shapes something concrete here:
 *
 *   - The one-seam rule. This file names no interop-facade type and no retained-runtime type at
 *     all, in code or in a string literal. It does not need to: the unit under test is a plain
 *     value object. The gate reads the constant pool of this class as well as the module's main
 *     classes, so a provenance reference is written the way a human reads it — `bookmark.clj:74`,
 *     `models/bookmark.clj:172-177` — never as a dotted namespace form.
 *   - No schema authority. Nothing here asserts, emits or executes DDL, and nothing constructs a
 *     table. The subject is the *mapping decision*, which the schema drives and this module
 *     mirrors.
 *   - Hermeticism. `:bookmarks:test` has no JDBC driver, no connection pool, no Metabase harness
 *     and no mocking library, and the build cannot acquire one — the version catalog declares
 *     none and `settings.gradle.kts` forbids a module-level repository. Every collaborator below
 *     is therefore hand-built from JDK interfaces, and no test opens, or can open, a database.
 *   - Fidelity. The three branches asserted here are the observable-behaviour contract behind
 *     "bookmark SQL output preserved per engine". None of them is softened, and no reference file
 *     was edited to make one pass.
 *
 * ## What this file is for, stated plainly
 *
 * `metabase.bookmarks.db.Dialect` is the only place in this module where an engine branch may
 * appear, and it owns four decisions: the `UNION ALL` NULL pad, the `ORDER BY` direction, the
 * observable NULL position that direction produces, and the `created_at` storage class. Those
 * four decisions are what make one Spring context correct on H2, PostgreSQL and MySQL at once, so
 * they are asserted here individually, exhaustively, and with the retained implementation's line
 * numbers attached — because the value of a fidelity assertion is mostly in a reader being able to
 * find what it is faithful *to*.
 *
 * `backend/bookmarks/PARITY.md` records this class in its section 8: it carries none of the 36
 * ported assertions and must not be counted towards them. The retained suite never unit-tests the
 * `mdb/db-type` branches — it covers them only indirectly, by running on each engine — so
 * everything here is new coverage of a decision the port had to make explicit.
 *
 * ## Two API facts that decide how these assertions are written
 *
 * Both were established by reading Exposed 1.3.0's own bytecode, and both would otherwise produce
 * a test that fails for a reason unrelated to what it is asserting:
 *
 *   1. An Exposed `Expression` renders itself in `toString`, `equals` AND `hashCode`, and
 *      rendering needs a live dialect. Two NULL pads therefore cannot be compared with `equals`,
 *      or printed, outside a transaction. They are compared structurally instead — `is Cast<*>`,
 *      the cast's target column type, and the runtime class of the wrapped expression.
 *   2. An Exposed `ColumnType` delegates `toString`, `equals` and `hashCode` to `sqlType()`, which
 *      also needs a live dialect. Two `created_at` mappings are therefore compared through their
 *      `storage` property, never with `assertEquals` on the column types themselves.
 *
 * A third fact shapes one assertion's scope: `Op.nullOp()` hands back a stateless singleton, so
 * "a fresh instance per call" is a property of the PostgreSQL cast branch alone — that branch
 * carries a `ColumnType`, whose nullability flag is mutable, and it is the only one that could
 * become shared mutable state across request threads.
 */
package metabase.bookmarks

import metabase.bookmarks.db.BookmarkCreatedAtOffsetColumnType
import metabase.bookmarks.db.BookmarkTimestampColumnType
import metabase.bookmarks.db.BookmarkTimestampConversion
import metabase.bookmarks.db.Dialect
import metabase.bookmarks.db.NullsPosition
import metabase.bookmarks.db.TimestampStorage
import org.jetbrains.exposed.v1.core.Cast
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLNGDialect
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit tests for the engine strategy of the ported `bookmarks` module.
 *
 * Every test is deterministic and hermetic: no wall clock, no random source, no sleep, no
 * ordering dependence between methods, no state shared across methods, and nothing asynchronous —
 * JUnit's default per-method lifecycle gives each test its own instance, and every collaborator a
 * test needs is built inside that test.
 */
class DialectTest {

    // =================================================================================
    // Fixtures and the hand-built hermeticism harness
    // =================================================================================

    /**
     * The four engine decisions of one [Dialect], captured as a value so the whole table can be
     * asserted in one comparison with one failure message.
     *
     * A data class rather than four separate assertions because the decisions are a *contract*
     * per engine: when one drifts, seeing the other three in the same failure output is what makes
     * the cause obvious.
     */
    private data class EngineContract(
        val timestampStorage: TimestampStorage,
        val orderingSortOrder: SortOrder,
        val orderingNullsPosition: NullsPosition,
        val castsUnionNullPad: Boolean,
    )

    /** Reads the four decisions off a [Dialect]. Touches nothing else and needs no database. */
    private fun contractOf(dialect: Dialect): EngineContract = EngineContract(
        timestampStorage = dialect.timestampStorage,
        orderingSortOrder = dialect.orderingSortOrder,
        orderingNullsPosition = dialect.orderingNullsPosition,
        castsUnionNullPad = dialect.castsUnionNullPad,
    )

    /**
     * Records the name of every contract method invoked on a stub, in invocation order.
     *
     * Deliberately not thread-safe and deliberately not shared: one recorder is created inside the
     * test that uses it, and the code under test is synchronous, so there is nothing to
     * synchronise. A `Collections.synchronizedList` here would only imply a concurrency the plan
     * forbids ("synchronous dispatch only").
     */
    private class CallRecorder {
        private val calls = mutableListOf<String>()

        fun record(name: String) {
            calls += name
        }

        /** An immutable snapshot, so an assertion cannot be invalidated by a later call. */
        fun recorded(): List<String> = calls.toList()
    }

    /**
     * Builds a recording stub for a JDBC interface.
     *
     * A dynamic proxy rather than a hand-written class, for a reason worth stating: `Connection`
     * declares over fifty methods and `DatabaseMetaData` closer to two hundred, none of them with
     * a default implementation, so implementing either by hand would bury this file in thousands
     * of lines that assert nothing — and each of those bodies would then have to duplicate the
     * recording behaviour that makes the stub useful. `java.lang.reflect.Proxy` is a plain JDK
     * mechanism operating on a public interface; it is not reflection into anything private, and
     * it needs no mocking library, which matters because this module's build has none and cannot
     * obtain one.
     *
     * `answer` handles the calls a test expects. Everything else fails the test where it happens,
     * naming the method, which is the whole point: an implementation that reached for a statement
     * or a second metadata read would be caught with a message that says so.
     *
     * `toString`, `hashCode` and `equals` are answered without being recorded. They are the JDK's
     * own contract on any object rather than a use of the JDBC interface, and a test framework or
     * a debugger may call them at any time — recording them would make the assertions depend on
     * who happened to be watching.
     */
    private fun <T : Any> recordingStub(
        contract: Class<T>,
        recorder: CallRecorder,
        answer: (Method) -> Any?,
    ): T {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "toString" -> "recording ${contract.simpleName}"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> {
                    recorder.record(method.name)
                    answer(method)
                }
            }
        }
        // The test class's own loader is used explicitly: it can see both `java.sql` and this
        // file's types, whereas the platform loader that owns the JDBC interfaces cannot see the
        // latter.
        val proxy = Proxy.newProxyInstance(DialectTest::class.java.classLoader, arrayOf(contract), handler)
        return contract.cast(proxy)
    }

    /** Fails the calling test, naming the database interaction that was not supposed to happen. */
    private fun refuse(contract: String, method: Method): Nothing = throw AssertionError(
        "Engine resolution called $contract.${method.name}(). Resolving the application database " +
            "engine must cost one metadata read and nothing more: it may not execute a statement, " +
            "read further metadata, or otherwise touch the database.",
    )

    /**
     * A [RowApi] that records every read made through it, with the class each typed read requested.
     *
     * A dynamic proxy for the same reason as the JDBC stubs above — and here specifically because
     * `RowApi`'s typed accessors are generic, so a hand-written implementation would have to restate
     * a variance signature this test has no interest in asserting. The recorded form includes the
     * arguments because that is the whole subject: which *class* the mapping asks the driver for is
     * what decides whether an offset survives, and a recorder that kept only the method name would
     * pass whatever it asked for.
     *
     * Every read answers `null`. The conversion is not exercised here — the tests above do that with
     * real values — so the answer is irrelevant and a real one would only invite the conclusion that
     * it mattered.
     */
    private fun recordingRow(recorder: CallRecorder): RowApi {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "toString" -> "recording RowApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> {
                    val rendered = args.orEmpty().joinToString(", ") { argument ->
                        if (argument is Class<*>) argument.name else argument.toString()
                    }
                    recorder.record("${method.name}($rendered)")
                    null
                }
            }
        }
        val proxy = Proxy.newProxyInstance(DialectTest::class.java.classLoader, arrayOf(RowApi::class.java), handler)
        return RowApi::class.java.cast(proxy)
    }

    /** A [DatabaseMetaData] that will answer the product name and refuse everything else. */
    private fun recordingMetaData(productName: String, recorder: CallRecorder): DatabaseMetaData =
        recordingStub(DatabaseMetaData::class.java, recorder) { method ->
            when (method.name) {
                "getDatabaseProductName" -> productName
                else -> refuse(DatabaseMetaData::class.java.simpleName, method)
            }
        }

    /** A [Connection] that will hand over its metadata and refuse everything else. */
    private fun recordingConnection(metaData: DatabaseMetaData, recorder: CallRecorder): Connection =
        recordingStub(Connection::class.java, recorder) { method ->
            when (method.name) {
                "getMetaData" -> metaData
                else -> refuse(Connection::class.java.simpleName, method)
            }
        }

    // =================================================================================
    // 1. The `UNION ALL` NULL pad — `models/bookmark.clj:74`
    //
    //     (let [as-null (when (= (mdb/db-type) :postgres) (h2x/->integer nil))
    //
    // `when` yields nil for every engine that is not PostgreSQL, so the pad is an
    // integer-cast NULL on one engine and a bare NULL on the other two. Each of the five
    // branches projects the same eight columns with four id columns padded
    // (`models/bookmark.clj:75-125`), so this one expression appears twenty times in the
    // list query and a mis-port would be uniform rather than partial.
    // =================================================================================

    @Test
    @DisplayName(
        "PostgreSQL pads a union branch with an integer-cast NULL — bookmark.clj:74; PostgreSQL " +
            "resolves an untyped union column to text and then cannot join it to an integer",
    )
    fun postgresProjectsAnIntegerCastNullPadInEveryUnionBranch() {
        assertTrue(
            Dialect.POSTGRES.castsUnionNullPad,
            "PostgreSQL must cast its union NULL pads: an untyped NULL column resolves to text, " +
                "and joining text to an integer fails outright.",
        )

        // Structural assertions only. Rendering the expression — including through `equals`,
        // `hashCode` or `toString`, all three of which build SQL — would need a live dialect.
        val cast = assertIs<Cast<*>>(
            Dialect.POSTGRES.unionNullPad(),
            "The PostgreSQL pad must be a cast expression, not a bare NULL.",
        )
        assertIs<IntegerColumnType>(
            cast.columnType,
            "The cast's target type must be an integer type: it is the type the four padded id " +
                "columns carry in the branches that own them.",
        )
        // The cast wraps the very expression the other two engines project unadorned, which is
        // what makes this a *pad plus a cast* rather than a different expression altogether. The
        // runtime classes are widened to `Class<*>` before comparison: Kotlin cannot unify two
        // projected `Class<out Expression<…>>` types, and the assertion is about class identity
        // rather than about either expression's element type.
        val bareNullPadClass: Class<*> = Dialect.H2.unionNullPad().javaClass
        val castOperandClass: Class<*> = cast.expr.javaClass
        assertEquals(
            bareNullPadClass,
            castOperandClass,
            "The PostgreSQL pad must be the same bare NULL the other engines project, wrapped in " +
                "an integer cast — the value being cast is unconditionally NULL.",
        )
    }

    @Test
    @DisplayName("H2 pads a union branch with a bare, uncast NULL — bookmark.clj:74")
    fun h2ProjectsABareUncastNullPad() {
        assertFalse(
            Dialect.H2.castsUnionNullPad,
            "H2 infers a union column's type without help, so the retained implementation binds " +
                "`as-null` to a plain nil for it.",
        )
        assertFalse(
            Dialect.H2.unionNullPad() is Cast<*>,
            "The H2 pad must be a bare NULL; a cast would be extra SQL the retained " +
                "implementation does not emit.",
        )
    }

    @Test
    @DisplayName("MySQL pads a union branch with a bare, uncast NULL — bookmark.clj:74")
    fun mysqlProjectsABareUncastNullPad() {
        assertFalse(
            Dialect.MYSQL.castsUnionNullPad,
            "MySQL infers a union column's type without help, so the retained implementation " +
                "binds `as-null` to a plain nil for it.",
        )
        assertFalse(
            Dialect.MYSQL.unionNullPad() is Cast<*>,
            "The MySQL pad must be a bare NULL; a cast would be extra SQL the retained " +
                "implementation does not emit.",
        )
    }

    @Test
    @DisplayName(
        "The cast is PostgreSQL's alone and H2 and MySQL agree with each other — bookmark.clj:74",
    )
    fun postgresIsTheOnlyEngineWhoseUnionNullPadIsCast() {
        assertEquals(
            setOf(Dialect.POSTGRES),
            Dialect.entries.filter { it.castsUnionNullPad }.toSet(),
            "Exactly one engine casts its union NULL pads. A second would emit SQL the retained " +
                "implementation does not, and none would break the list query on PostgreSQL.",
        )

        // Class identity, not equality: the expressions cannot be compared without a dialect, and
        // the classes are widened to `Class<*>` because Kotlin cannot unify two projected
        // `Class<out Expression<…>>` types.
        val h2PadClass: Class<*> = Dialect.H2.unionNullPad().javaClass
        val mysqlPadClass: Class<*> = Dialect.MYSQL.unionNullPad().javaClass
        val postgresPadClass: Class<*> = Dialect.POSTGRES.unionNullPad().javaClass

        assertEquals(
            h2PadClass,
            mysqlPadClass,
            "H2 and MySQL must project the identical bare NULL expression as each other.",
        )
        assertNotEquals(
            h2PadClass,
            postgresPadClass,
            "The PostgreSQL pad must remain distinguishable from the bare one; if the two ever " +
                "coincide, one of the two engines is emitting the wrong SQL.",
        )
    }

    @Test
    @DisplayName(
        "Each PostgreSQL pad is its own instance, so no column type is shared across request " +
            "threads — bookmark.clj:74",
    )
    fun eachPostgresUnionNullPadCallReturnsItsOwnCastInstance() {
        // Scoped to PostgreSQL deliberately. An Exposed column type carries its nullability as
        // mutable state, and the cast is the only branch that holds one; the bare NULL the other
        // two engines project is a stateless singleton, so freshness is neither available for it
        // nor meaningful.
        assertNotSame(
            Dialect.POSTGRES.unionNullPad(),
            Dialect.POSTGRES.unionNullPad(),
            "A shared cast would be shared mutable state across request threads, since its " +
                "column type's nullability flag is mutable.",
        )
    }

    // =================================================================================
    // 2. The `ORDER BY` direction — `models/bookmark.clj:172-177`
    //
    //     :order-by [[:bookmark_ordering.ordering (case (mdb/db-type)
    //                                               (:postgres :h2) :asc-nulls-last
    //                                               :mysql          :asc)]
    //                [:created_at :desc]]
    //
    // The primary sort key is nullable: it comes from a LEFT JOIN onto `bookmark_ordering`
    // (`models/bookmark.clj:157-160`), so a bookmark the user has never reordered sorts on a
    // NULL. Where those rows land is therefore an observable property of `GET /api/bookmark`,
    // and it differs by engine.
    // =================================================================================

    @Test
    @DisplayName("PostgreSQL orders by ordering ascending, NULLS LAST — bookmark.clj:172-177")
    fun postgresOrdersByOrderingAscendingWithNullsLast() {
        assertEquals(
            SortOrder.ASC_NULLS_LAST,
            Dialect.POSTGRES.orderingSortOrder,
            "The retained implementation selects :asc-nulls-last for :postgres.",
        )
        assertEquals(
            NullsPosition.LAST,
            Dialect.POSTGRES.orderingNullsPosition,
            "NULLS LAST is honoured, so unordered bookmarks follow every ordered one.",
        )
    }

    @Test
    @DisplayName("H2 orders by ordering ascending, NULLS LAST — bookmark.clj:172-177")
    fun h2OrdersByOrderingAscendingWithNullsLast() {
        assertEquals(
            SortOrder.ASC_NULLS_LAST,
            Dialect.H2.orderingSortOrder,
            "The retained implementation selects :asc-nulls-last for :h2, in the same case " +
                "branch as :postgres.",
        )
        assertEquals(
            NullsPosition.LAST,
            Dialect.H2.orderingNullsPosition,
            "NULLS LAST is honoured, so unordered bookmarks follow every ordered one.",
        )
    }

    @Test
    @DisplayName(
        "MySQL emits plain ASC — bookmark.clj:172-177; the source's NULLS-LAST comment at " +
            ":173-174 is factually wrong and must not be acted on",
    )
    fun mysqlOrdersByOrderingWithAPlainAscendingDirection() {
        // READ THIS BEFORE "FIXING" THE MYSQL BRANCH.
        //
        // The retained implementation carries an inline comment at bookmark.clj:173-174 saying
        // that NULLS LAST "is not supported by MySQL, but this is default behavior for MySQL
        // anyway". The first half is true; the second half is false. MySQL sorts NULLs FIRST under
        // a plain ASC, so what that branch observably produces is the opposite of what its comment
        // claims.
        //
        // Fidelity means reproducing the code's behaviour, not the comment's intent. Changing this
        // branch to ASC_NULLS_LAST would be doubly wrong: MySQL rejects the NULLS LAST syntax
        // outright, and even if it accepted it, the row order of GET /api/bookmark on MySQL would
        // change — silently, for every caller whose bookmarks are not all reordered — and the
        // golden-dataset comparison that asserts the per-engine expected order would break.
        //
        // This test exists so that edit cannot be made quietly. It asserts what MySQL emits, and
        // asserts what it must NOT emit.
        assertEquals(
            SortOrder.ASC,
            Dialect.MYSQL.orderingSortOrder,
            "The retained implementation selects a plain :asc for :mysql.",
        )
        assertNotEquals(
            SortOrder.ASC_NULLS_LAST,
            Dialect.MYSQL.orderingSortOrder,
            "MySQL must not be 'corrected' to NULLS LAST: it rejects the syntax, and the row " +
                "order of GET /api/bookmark would change.",
        )
        assertFalse(
            Dialect.MYSQL.orderingSortOrder.code.contains("NULLS", ignoreCase = true),
            "MySQL must emit no NULLS clause of any kind — not NULLS LAST and not NULLS FIRST.",
        )
    }

    @Test
    @DisplayName(
        "MySQL observably places unordered bookmarks first — the consequence of plain ASC, " +
            "recorded so it is asserted rather than tolerated",
    )
    fun mysqlObservablyPlacesUnorderedBookmarksFirst() {
        assertEquals(
            NullsPosition.FIRST,
            Dialect.MYSQL.orderingNullsPosition,
            "A plain ASC on MySQL sorts NULLs first, so bookmarks with no ordering row lead the " +
                "list rather than trailing it. This is the retained behaviour, and it is what the " +
                "golden-dataset comparison expects on MySQL.",
        )
        assertNotEquals(
            Dialect.POSTGRES.orderingNullsPosition,
            Dialect.MYSQL.orderingNullsPosition,
            "The NULL position genuinely differs by engine. If these ever agree, either a sort " +
                "order or a recorded position has been changed in isolation.",
        )
    }

    @Test
    @DisplayName(
        "Every engine's sort direction and its recorded NULL position agree — the two properties " +
            "cannot be changed one at a time",
    )
    fun theSortDirectionAndTheRecordedNullsPositionAgreeForEveryEngine() {
        Dialect.entries.forEach { dialect ->
            // Exhaustive over the engines rather than over the sort orders, because the position a
            // direction produces is an engine property and not a property of the clause: a plain
            // ASC puts NULLs last on PostgreSQL and first on MySQL. There is no `else`, so adding
            // a fourth engine stops compiling here until its position is stated.
            val expected = when (dialect) {
                // Emits NULLS LAST explicitly, and both engines honour it.
                Dialect.POSTGRES, Dialect.H2 -> NullsPosition.LAST
                // Emits no NULLS clause at all; MySQL's own ASC default puts NULLs first.
                Dialect.MYSQL -> NullsPosition.FIRST
            }
            assertEquals(
                expected,
                dialect.orderingNullsPosition,
                "$dialect emits ${dialect.orderingSortOrder.code} but records its NULLs as " +
                    "${dialect.orderingNullsPosition}. The direction and the observable position " +
                    "have been changed independently, which is exactly how the MySQL branch gets " +
                    "'fixed' by mistake.",
            )

            // The half of the linkage that holds on every engine: where the clause is emitted it
            // is honoured, so the recorded position must be LAST.
            if (dialect.orderingSortOrder == SortOrder.ASC_NULLS_LAST) {
                assertEquals(
                    NullsPosition.LAST,
                    dialect.orderingNullsPosition,
                    "$dialect emits an explicit NULLS LAST, so its recorded NULL position cannot " +
                        "be anything but LAST.",
                )
            }
        }
    }

    // =================================================================================
    // 3. The `created_at` storage class
    //
    // The column is not one shape across the three engines, and the divergence is the
    // schema's rather than this module's:
    //
    //   PostgreSQL   timestamp with time zone DEFAULT now() NOT NULL          — zoned
    //   H2           TIMESTAMP WITH TIME ZONE DEFAULT LOCALTIMESTAMP NOT NULL — zoned
    //   MySQL        timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)       — naive
    //
    // Two consequences are asserted below and one is deliberately not. H2's default
    // expression differs from PostgreSQL's — LOCALTIMESTAMP against now() — but a DDL
    // default is not a mapping, this module authors neither, and the serialized form is
    // captured per engine by the differential suite. So the *storage class* is the subject
    // here, and the default expression is not.
    // =================================================================================

    @Test
    @DisplayName("PostgreSQL stores created_at as a zoned timestamp — the value carries its offset")
    fun postgresStoresCreatedAtAsAZonedTimestamp() {
        assertEquals(
            TimestampStorage.ZONED,
            Dialect.POSTGRES.timestampStorage,
            "PostgreSQL declares created_at as `timestamp with time zone`.",
        )
        // The mapping handed to the table definitions must agree with the recorded storage class;
        // `storage` is compared rather than the column types themselves, which cannot be compared
        // without a live dialect.
        assertEquals(
            TimestampStorage.ZONED,
            Dialect.POSTGRES.createdAtColumnType().storage,
            "The column type must map the storage class the engine actually uses.",
        )
    }

    @Test
    @DisplayName("H2 stores created_at as a zoned timestamp — the same storage class as PostgreSQL")
    fun h2StoresCreatedAtAsAZonedTimestamp() {
        assertEquals(
            TimestampStorage.ZONED,
            Dialect.H2.timestampStorage,
            "H2 declares created_at as `TIMESTAMP WITH TIME ZONE`. Its DDL default is " +
                "LOCALTIMESTAMP where PostgreSQL's is now(), which is a different rendering of " +
                "the same intent and not a difference in storage class.",
        )
        assertEquals(
            TimestampStorage.ZONED,
            Dialect.H2.createdAtColumnType().storage,
            "The column type must map the storage class the engine actually uses.",
        )
    }

    @Test
    @DisplayName("MySQL stores created_at as a naive timestamp(6) — no zone to keep an offset in")
    fun mysqlStoresCreatedAtAsANaiveTimestampWithNoZone() {
        assertEquals(
            TimestampStorage.NAIVE,
            Dialect.MYSQL.timestampStorage,
            "MySQL and MariaDB declare created_at as `timestamp(6)`, which has nowhere to keep " +
                "an offset. Treating it as zoned would let the driver apply its own zone " +
                "arithmetic to a value that carries none.",
        )
        assertEquals(
            TimestampStorage.NAIVE,
            Dialect.MYSQL.createdAtColumnType().storage,
            "The column type must map the storage class the engine actually uses.",
        )
    }

    @Test
    @DisplayName("The zoned engines agree with each other and MySQL differs — the split is real")
    fun theZonedEnginesAgreeAndMysqlDiffersOnCreatedAtStorage() {
        assertEquals(
            Dialect.POSTGRES.timestampStorage,
            Dialect.H2.timestampStorage,
            "PostgreSQL and H2 share one storage class for created_at.",
        )
        assertNotEquals(
            Dialect.H2.timestampStorage,
            Dialect.MYSQL.timestampStorage,
            "MySQL's storage class must stay distinct. Collapsing the two would map a naive " +
                "column as zoned, or the reverse, on one of the three supported engines.",
        )
    }

    @Test
    @DisplayName("The zoned mapping binds an offset-carrying value at UTC, so the driver guesses nothing")
    fun theZonedMappingBindsAnOffsetCarryingValueAtUtc() {
        val bound = Dialect.POSTGRES.createdAtColumnType().notNullValueToDB(FIXED_INSTANT)

        val offsetValue = assertIs<OffsetDateTime>(
            bound,
            "A zoned column must be bound an offset-carrying value; a bare wall clock would " +
                "leave the offset to the driver's session settings.",
        )
        assertEquals(
            ZoneOffset.UTC,
            offsetValue.offset,
            "The bound offset must be UTC, which is deterministic and independent of the host's " +
                "configuration.",
        )
        assertEquals(
            FIXED_INSTANT,
            offsetValue.toInstant(),
            "Binding must not move the instant.",
        )
    }

    @Test
    @DisplayName("The naive mapping binds a bare wall clock in the host zone — jdbc_protocols.clj:51-58")
    fun theNaiveMappingBindsABareWallClockInTheHostZone() {
        // The zone is NOT UTC. The retained writer converts an OffsetDateTime for MySQL with
        // `(let [offset (.. (t/zone-id) getRules (getOffset (t/instant t)))] …)`
        // (src/metabase/app_db/jdbc_protocols.clj:51-58) — the JVM default zone's offset at that
        // instant — and the retained reader interprets the value back in the same zone
        // (`:134`). Binding at UTC while reading at the host zone, or the reverse, would move the
        // instant by the host's offset on every non-UTC instance.
        val bound = Dialect.MYSQL.createdAtColumnType().notNullValueToDB(FIXED_INSTANT)

        val localValue = assertIs<LocalDateTime>(
            bound,
            "A naive timestamp(6) column must be bound a zoneless value; an offset-carrying one " +
                "would ask the column to store something it cannot.",
        )
        assertEquals(
            LocalDateTime.ofInstant(FIXED_INSTANT, BookmarkTimestampConversion.hostZone()),
            localValue,
            "The bound wall clock must be the instant expressed in the host zone, which is the " +
                "zone the retained writer uses and the zone the reader interprets it back in.",
        )
        assertEquals(
            FIXED_INSTANT,
            localValue.atZone(BookmarkTimestampConversion.hostZone()).toInstant(),
            "Binding must not move the instant: read back in the same zone, the wall clock is the " +
                "same moment that went in.",
        )
    }

    @Test
    @DisplayName("A naive reading is interpreted in the host zone, not at UTC — jdbc_protocols.clj:128-136")
    fun aNaiveReadingIsInterpretedInTheHostZoneRatherThanAtUtc() {
        // This is the case the gates cannot see. Both the Clojure aliases and the Gradle test tasks
        // fix `-Duser.timezone=UTC` (backend/gradle.properties:58), so `ZoneId.systemDefault()` is
        // UTC under CI and interpreting a naive value at UTC looks correct. The zone is therefore
        // supplied explicitly here — mutating the JVM default would be a global side effect shared
        // with every other test on this fork.
        //
        // Retained arithmetic, for the wall clock 2026-08-23T01:55:00.594648 in Europe/Berlin
        // (+02:00 in August): `(t/offset-date-time t (t/zone-id))` attaches +02:00, and
        // `with-offset-same-instant … 0` then yields 2026-08-22T23:55:00.594648Z. The instant is
        // two hours EARLIER than the wall clock read at face value, which is exactly the error a
        // UTC interpretation makes.
        val wallClock = LocalDateTime.parse("2026-08-23T01:55:00.594648")

        val converted = BookmarkTimestampConversion.offsetDateTimeFromDB(
            wallClock,
            TimestampStorage.NAIVE,
            BERLIN,
        )

        assertEquals(
            FIXED_INSTANT,
            converted.toInstant(),
            "A naive wall clock must be interpreted in the host zone: read at UTC instead, this " +
                "value would be two hours off on any instance whose JVM is not at UTC.",
        )
        assertEquals(
            ZoneOffset.UTC,
            converted.offset,
            "Having interpreted it, the retained conversion shifts to offset 0, so the rendered " +
                "offset on MySQL is always Z — jdbc_protocols.clj:135.",
        )
        assertNotEquals(
            wallClock.atOffset(ZoneOffset.UTC).toInstant(),
            converted.toInstant(),
            "The assertion above must be able to fail: at UTC this value is a different instant, " +
                "so the test is not passing by coincidence of zone.",
        )
    }

    @Test
    @DisplayName("A zoned reading keeps the offset the driver reported — jdbc_protocols.clj:138-140")
    fun aZonedReadingKeepsTheOffsetTheDriverReported() {
        // H2 declares created_at as TIMESTAMP WITH TIME ZONE and stores whatever offset was in
        // force when its LOCALTIMESTAMP default fired, and the retained reader asks the driver for
        // an OffsetDateTime and renders that offset verbatim. Normalising to UTC here would keep
        // the instant right and the response body wrong.
        val driverValue = OffsetDateTime.parse("2026-08-23T01:55:00.594648+02:00")

        val converted = BookmarkTimestampConversion.offsetDateTimeFromDB(
            driverValue,
            TimestampStorage.ZONED,
            BERLIN,
        )

        assertEquals(
            ZoneOffset.ofHours(2),
            converted.offset,
            "The driver's offset must survive the mapping; it is the only place it exists.",
        )
        assertEquals(
            FIXED_INSTANT,
            converted.toInstant(),
            "Preserving the offset must not move the instant.",
        )
        assertEquals(
            FIXED_INSTANT,
            BookmarkTimestampConversion.instantFromDB(driverValue, TimestampStorage.ZONED, BERLIN),
            "The instant-only reduction must agree with the offset-carrying one, since the list " +
                "query uses the former and the create read-back the latter.",
        )
    }

    @Test
    @DisplayName("The driver is asked for the class the retained reader asks for, per storage class")
    fun theDriverIsAskedForTheClassTheRetainedReaderAsksFor() {
        // `read-column` asks for an OffsetDateTime for an offset-carrying column and a
        // LocalDateTime for a naive one (src/metabase/app_db/jdbc_protocols.clj:122-140). Asking
        // untyped instead is what loses H2's offset before any later code could recover it, so the
        // request itself is asserted rather than only its result.
        val recorder = CallRecorder()
        val row = recordingRow(recorder)

        BookmarkTimestampConversion.readFromDriver(row, 4, TimestampStorage.ZONED)
        BookmarkTimestampConversion.readFromDriver(row, 4, TimestampStorage.NAIVE)

        assertEquals(
            listOf(
                "getObject(4, ${OffsetDateTime::class.java.name})",
                "getObject(4, ${LocalDateTime::class.java.name})",
            ),
            recorder.recorded(),
            "A zoned column must be requested as an OffsetDateTime and a naive one as a " +
                "LocalDateTime, in that order and with no untyped fallback.",
        )
    }

    @Test
    @DisplayName("A JDBC Timestamp reading is interpreted through its wall clock, on both storage classes")
    fun aJdbcTimestampReadingIsInterpretedThroughItsWallClock() {
        // Some drivers answer an untyped read with a java.sql.Timestamp. It carries a wall clock
        // that the driver already interpreted in the JVM default zone, so recovering the wall clock
        // and re-interpreting it in the supplied zone is the same arithmetic and loses nothing —
        // and it is what makes the zone argument meaningful for this shape too.
        val wallClock = LocalDateTime.parse("2026-08-23T01:55:00.594648")
        val timestamp = Timestamp.valueOf(wallClock)

        assertEquals(
            FIXED_INSTANT,
            BookmarkTimestampConversion.instantFromDB(timestamp, TimestampStorage.NAIVE, BERLIN),
            "A naive Timestamp must yield the instant its wall clock names in the host zone.",
        )
        assertEquals(
            ZoneOffset.ofHours(2),
            BookmarkTimestampConversion.offsetDateTimeFromDB(timestamp, TimestampStorage.ZONED, BERLIN).offset,
            "A zoned Timestamp has no offset of its own, so the zone it is interpreted in supplies " +
                "one rather than the mapping inventing UTC.",
        )
    }

    @Test
    @DisplayName("A naive round trip through a non-UTC host zone is lossless")
    fun aNaiveRoundTripThroughANonUtcHostZoneIsLossless() {
        // The read and the write must agree on the zone or a naive column silently shifts the
        // instant by the host's offset. Both directions are exercised with the same non-UTC zone,
        // which is the only way to observe the agreement at all.
        val bound = BookmarkTimestampConversion.driverValueFor(FIXED_INSTANT, TimestampStorage.NAIVE, BERLIN)

        val wallClock = assertIs<LocalDateTime>(bound, "A naive column is bound a zoneless value.")
        assertEquals(
            FIXED_INSTANT,
            BookmarkTimestampConversion.instantFromDB(wallClock, TimestampStorage.NAIVE, BERLIN),
            "What the write produced the read must return unchanged, on a host that is not at UTC.",
        )
    }

    @Test
    @DisplayName(
        "Every engine canonicalises created_at to one instant representation, so a response body " +
            "cannot depend on the application database",
    )
    fun everyEngineCanonicalisesCreatedAtToTheSameInstant() {
        // The round trip is bind-then-read through each engine's own mapping, which is the pair of
        // conversions a real row actually travels. Both halves are pure in-memory transformations,
        // so no database is involved and none is available.
        val canonicalPerEngine = Dialect.entries.associateWith { dialect ->
            val columnType = dialect.createdAtColumnType()
            columnType.valueFromDB(columnType.notNullValueToDB(FIXED_INSTANT))
        }

        canonicalPerEngine.forEach { (dialect, canonical) ->
            assertEquals(
                FIXED_INSTANT,
                canonical,
                "$dialect must read back the instant it was given, whatever shape it stores it in.",
            )
        }
        assertEquals(
            1,
            canonicalPerEngine.values.distinct().size,
            "All three engines must canonicalise to a single instant representation. A second " +
                "distinct value would mean the zoned/naive difference reaching a response body, " +
                "and it would make the golden-dataset comparison's canonicalisation unsound.",
        )
    }

    @Test
    @DisplayName(
        "The canonical created_at keeps microsecond precision and a Zulu rendering — the lexical " +
            "form observed from the retained implementation",
    )
    fun theCanonicalCreatedAtKeepsMicrosecondPrecisionAndZuluRendering() {
        // Reducing the parity question to "it parses and falls in a plausible window" would let a
        // different fractional precision through unnoticed, so the precision is asserted: the
        // columns declare microseconds and the observed baseline carries six digits.
        //
        // What is asserted here is the *canonical instant*, not the response body. The two are not
        // the same thing and must not be conflated: `Instant.toString` groups the fraction in
        // threes, whereas the retained encoder's `:iso-offset-date-time`
        // (src/metabase/util/date_2.clj:59-67) emits the minimum number of digits, so the two agree
        // at six digits and diverge at, say, one. The response rendering — including which offset
        // each engine renders at — belongs to the service and is asserted in BookmarkServiceTest.
        Dialect.entries.forEach { dialect ->
            val columnType = dialect.createdAtColumnType()
            val canonical = columnType.valueFromDB(columnType.notNullValueToDB(FIXED_INSTANT))

            assertEquals(
                FIXED_INSTANT_RENDERED,
                canonical.toString(),
                "On $dialect the canonical instant must keep all six fractional digits; losing " +
                    "precision here would lose it from the response too.",
            )
        }
    }

    @Test
    @DisplayName(
        "The late-resolving created_at mapping defers the engine question to its first use, so " +
            "module initialization opens no connection",
    )
    fun theLateResolvingCreatedAtMappingDefersResolutionToItsFirstUse() {
        // A mapping pinned to a known engine answers with nothing in scope at all: this is the
        // variant a unit test can use, and the reason the storage class is exposed as a property.
        assertEquals(
            TimestampStorage.NAIVE,
            BookmarkTimestampColumnType.fixed(TimestampStorage.NAIVE).storage,
            "A pinned mapping is a constant and must need no engine, no transaction and no " +
                "connection.",
        )

        // Constructing the late-resolving variant must not resolve anything. Table objects are
        // class-initialised long before an engine is known — and, in a release build, are reached
        // by an ahead-of-time sweep when no database exists at all — so a resolver that ran here
        // would make module initialization fail rather than merely be slow.
        val lateResolving = BookmarkTimestampColumnType.lateResolving()

        // And asking it is what demands a transaction. Any failure satisfies this: the assertion
        // is that resolution happens at the point of use, not which exception the absence of a
        // transaction produces — that belongs to the persistence library, not to this module.
        assertFails(
            "Reading the late-resolving storage class outside a transaction must fail rather than " +
                "invent an engine: a guessed engine would apply the wrong sort order and the " +
                "wrong NULL pad with nothing in the log to explain it.",
        ) {
            lateResolving.storage
        }
    }

    // =================================================================================
    // 4. Engine identification, and MariaDB folding onto MySQL
    //
    // The retained application asserts the permitted engine set as a precondition:
    // `app_db/connection.clj:79` requires the application database's type to be one of
    // `:h2`, `:mysql` or `:postgres`. MariaDB never appears there because it is already
    // folded into `:mysql` upstream — the application database's MySQL driver is in fact
    // MariaDB Connector/J — so the port has to fold it too, at the one point where a
    // product name becomes an engine.
    //
    // Every test below drives identification with a value the caller already holds: a
    // product name, or a dialect the persistence library has already resolved. Nothing
    // connects, because nothing here can.
    // =================================================================================

    @Test
    @DisplayName("MariaDB resolves to the MySQL engine, whatever the driver's casing — app_db/connection.clj:79")
    fun mariaDbResolvesToTheMysqlEngineWhateverTheCasing() {
        // The resolver lower-cases with the root locale before matching, so casing cannot change
        // the answer — and the root locale is what stops a Turkish default locale from mapping the
        // capital I in `MariaDB` to a dotless one and missing the match altogether.
        listOf("MariaDB", "mariadb", "MARIADB", "MariaDB 12.2.4", " MariaDB ").forEach { productName ->
            assertEquals(
                Dialect.MYSQL,
                Dialect.fromProductName(productName),
                "MariaDB reported as '$productName' must fold onto the MySQL engine: the retained " +
                    "application has no MariaDB engine type, and the repository's own " +
                    "application-database matrix treats the two as one.",
            )
        }
    }

    @Test
    @DisplayName("MySQL and MariaDB share every engine decision, because they resolve to one value")
    fun mysqlAndMariaDbShareEveryEngineDecision() {
        val fromMysql = Dialect.fromProductName("MySQL")
        val fromMariaDb = Dialect.fromProductName("MariaDB")

        // Enum members are singletons, so identity is the strongest available statement that the
        // fold is total: it makes every decision coincide by construction rather than by four
        // separate agreements that could later drift apart.
        assertSame(
            fromMysql,
            fromMariaDb,
            "The fold must produce the same engine value, not merely an equivalent one.",
        )
        assertEquals(
            contractOf(fromMysql),
            contractOf(fromMariaDb),
            "MariaDB must inherit the sort direction, the NULL pad and the naive created_at " +
                "storage class MySQL uses.",
        )
    }

    @Test
    @DisplayName("The three supported product names resolve, including driver-suffixed forms")
    fun theThreeSupportedProductNamesResolve() {
        // Prefix matching rather than exact equality, because a driver may append a qualifier to
        // the product name and `postgres` has to cover both `PostgreSQL` and a bare `postgres`.
        mapOf(
            "PostgreSQL" to Dialect.POSTGRES,
            "postgres" to Dialect.POSTGRES,
            "PostgreSQL 18.6" to Dialect.POSTGRES,
            "H2" to Dialect.H2,
            "h2" to Dialect.H2,
            "MySQL" to Dialect.MYSQL,
            "mysql" to Dialect.MYSQL,
            "MySQL Community Server" to Dialect.MYSQL,
        ).forEach { (productName, expected) ->
            assertEquals(
                expected,
                Dialect.fromProductName(productName),
                "'$productName' must resolve to $expected.",
            )
        }
    }

    @Test
    @DisplayName("An unsupported product name is refused rather than defaulted to an engine")
    fun anUnsupportedProductNameIsRefusedRatherThanDefaulted() {
        // Failing loudly is the point. Defaulting would apply one engine's sort order and NULL pad
        // to another engine's database, producing wrong rows in the wrong order with no error
        // anywhere — and the retained application refuses the same set at
        // `app_db/connection.clj:79`, so this is fidelity as much as hygiene.
        listOf("Oracle", "Microsoft SQL Server", "SQLite", "Db2").forEach { productName ->
            val failure = assertFailsWith<IllegalArgumentException>(
                "'$productName' is not a supported application database and must be refused.",
            ) {
                Dialect.fromProductName(productName)
            }
            assertTrue(
                failure.message.orEmpty().contains(productName),
                "The failure must name the offending product so the driver responsible is " +
                    "identifiable from the message alone; got: ${failure.message}",
            )
        }
    }

    @Test
    @DisplayName("A blank product name is refused, since a driver that reports nothing identifies nothing")
    fun aBlankProductNameIsRefused() {
        listOf("", " ", "\t", "\n").forEach { productName ->
            assertFailsWith<IllegalArgumentException>(
                "A blank product name must be refused rather than treated as an unknown engine.",
            ) {
                Dialect.fromProductName(productName)
            }
        }
    }

    @Test
    @DisplayName("An already-resolved dialect is folded structurally, so a driver variant needs no new name")
    fun anAlreadyResolvedDialectIsFoldedStructurally() {
        // Structural rather than name-based, and the class hierarchy does the folding: the MariaDB
        // dialect extends the MySQL one, and the alternative PostgreSQL driver's dialect extends
        // the PostgreSQL one. Constructing these is a value construction — no connection is
        // opened, and none could be, since this module's test runtime carries no driver.
        assertEquals(Dialect.POSTGRES, Dialect.of(PostgreSQLDialect()), "PostgreSQL must resolve to POSTGRES.")
        assertEquals(
            Dialect.POSTGRES,
            Dialect.of(PostgreSQLNGDialect()),
            "The alternative PostgreSQL driver's dialect extends the PostgreSQL one and must " +
                "resolve to POSTGRES rather than falling through to a name lookup.",
        )
        assertEquals(Dialect.H2, Dialect.of(H2Dialect()), "H2 must resolve to H2.")
        assertEquals(Dialect.MYSQL, Dialect.of(MysqlDialect()), "MySQL must resolve to MYSQL.")
        assertEquals(
            Dialect.MYSQL,
            Dialect.of(MariaDBDialect()),
            "The MariaDB dialect extends the MySQL one, so the fold onto MYSQL happens by " +
                "hierarchy and not by a second name match.",
        )
    }

    // =================================================================================
    // 5. Exhaustiveness, non-collapse, and the negative guarantees
    //
    // The three sections above assert each branch. This one asserts that the set of
    // branches is complete, that no two branches have quietly become one, and that
    // answering any of them costs nothing at the database.
    // =================================================================================

    @Test
    @DisplayName(
        "The engine set mirrors the retained application's three supported engines — " +
            "app_db/connection.clj:79",
    )
    fun theEngineSetMirrorsTheRetainedApplicationsSupportedEngines() {
        assertEquals(
            setOf("POSTGRES", "H2", "MYSQL"),
            Dialect.entries.map { it.name }.toSet(),
            "The engine set must mirror the retained precondition's three-element set. A fourth " +
                "member here would be an engine the retained application refuses to run on, and " +
                "a missing one an engine it does run on.",
        )
        assertEquals(
            Dialect.entries.size,
            Dialect.entries.map { it.name }.toSet().size,
            "Engine names must be distinct.",
        )
    }

    @Test
    @DisplayName("Every engine answers all four decisions explicitly, with none falling through to a default")
    fun everyEngineAnswersAllFourDecisionsExplicitly() {
        // The expected table is stated here in full, per engine, inside a `when` with no `else`.
        // That is what makes this exhaustiveness real rather than decorative: a fourth engine does
        // not silently satisfy a count, it stops this file compiling until its four decisions are
        // written down — which is exactly the review the addition deserves.
        Dialect.entries.forEach { dialect ->
            val expected = when (dialect) {
                Dialect.POSTGRES -> EngineContract(
                    timestampStorage = TimestampStorage.ZONED,
                    orderingSortOrder = SortOrder.ASC_NULLS_LAST,
                    orderingNullsPosition = NullsPosition.LAST,
                    castsUnionNullPad = true,
                )
                Dialect.H2 -> EngineContract(
                    timestampStorage = TimestampStorage.ZONED,
                    orderingSortOrder = SortOrder.ASC_NULLS_LAST,
                    orderingNullsPosition = NullsPosition.LAST,
                    castsUnionNullPad = false,
                )
                Dialect.MYSQL -> EngineContract(
                    timestampStorage = TimestampStorage.NAIVE,
                    orderingSortOrder = SortOrder.ASC,
                    orderingNullsPosition = NullsPosition.FIRST,
                    castsUnionNullPad = false,
                )
            }
            assertEquals(
                expected,
                contractOf(dialect),
                "$dialect's engine decisions have drifted from the retained implementation's " +
                    "branches at bookmark.clj:74 and bookmark.clj:172-177 and the schema's " +
                    "created_at storage class.",
            )
        }
    }

    @Test
    @DisplayName("PostgreSQL and H2 agree and MySQL differs on the sort direction and the created_at class")
    fun postgresAndH2AgreeAndMysqlDiffersWhereTheSourceSplitsThem() {
        // Non-collapse, stated once for the two decisions the retained implementation and the
        // schema split the same way. A collapse in either direction is a silent behaviour change:
        // one engine would get another's SQL.
        assertEquals(
            Dialect.POSTGRES.orderingSortOrder,
            Dialect.H2.orderingSortOrder,
            "The retained implementation puts :postgres and :h2 in one case branch.",
        )
        assertNotEquals(
            Dialect.H2.orderingSortOrder,
            Dialect.MYSQL.orderingSortOrder,
            "MySQL's direction must stay distinct: it is the branch that emits no NULLS clause.",
        )
        assertEquals(
            Dialect.POSTGRES.timestampStorage,
            Dialect.H2.timestampStorage,
            "The schema declares created_at as a zoned timestamp on both engines.",
        )
        assertNotEquals(
            Dialect.H2.timestampStorage,
            Dialect.MYSQL.timestampStorage,
            "MySQL's naive timestamp(6) must stay distinct from the zoned class.",
        )
    }

    @Test
    @DisplayName("The NULL-pad grouping is a different grouping from the sort and created_at one")
    fun theNullPadGroupingIsNotTheSortAndTimestampGrouping() {
        // PostgreSQL and H2 agree on the sort direction AND on the created_at class, but they
        // agree for two unrelated reasons — and on the NULL pad they do not agree at all. Merging
        // the two groupings into one "is it PostgreSQL-like" predicate would look like a
        // simplification and would mis-answer for any future engine that shared one and not the
        // other, so the distinctness is asserted rather than left to a comment.
        val castsPad = Dialect.entries.filter { it.castsUnionNullPad }.toSet()
        val sortsNullsLast = Dialect.entries.filter { it.orderingNullsPosition == NullsPosition.LAST }.toSet()
        val storesZoned = Dialect.entries.filter { it.timestampStorage == TimestampStorage.ZONED }.toSet()

        assertEquals(setOf(Dialect.POSTGRES), castsPad, "Only PostgreSQL casts its union NULL pads.")
        assertEquals(
            setOf(Dialect.POSTGRES, Dialect.H2),
            sortsNullsLast,
            "PostgreSQL and H2 are the engines whose unordered bookmarks sort last.",
        )
        assertEquals(
            sortsNullsLast,
            storesZoned,
            "These two groupings coincide on this engine set — which is a coincidence of these " +
                "three engines, not a rule to build on.",
        )
        assertNotEquals(
            castsPad,
            sortsNullsLast,
            "The NULL-pad grouping is genuinely different. Any code that treats one grouping as " +
                "the other is wrong for H2 today, not merely fragile in future.",
        )
    }

    @Test
    @DisplayName("Resolving an engine from JDBC metadata reads the product name and nothing else")
    fun resolvingAnEngineFromJdbcMetadataReadsOnlyTheProductName() {
        val recorder = CallRecorder()
        val metaData = recordingMetaData("PostgreSQL", recorder)

        assertEquals(Dialect.POSTGRES, Dialect.of(metaData), "The reported product must decide the engine.")
        assertEquals(
            listOf("getDatabaseProductName"),
            recorder.recorded(),
            "Engine resolution must cost exactly one metadata read. Anything more is work done " +
                "per transaction, on the request thread, for a question a single string answers.",
        )
    }

    @Test
    @DisplayName("Resolving an engine from a connection opens no statement and issues no query")
    fun resolvingAnEngineFromAConnectionOpensNoStatementOrQuery() {
        val recorder = CallRecorder()
        val connection = recordingConnection(recordingMetaData("MySQL", recorder), recorder)

        assertEquals(Dialect.MYSQL, Dialect.of(connection), "The connection's product must decide the engine.")
        // The stub refuses every other method with a diagnostic, so a statement, a query or a
        // second metadata read would fail this test where it happened rather than merely change
        // this list.
        assertEquals(
            listOf("getMetaData", "getDatabaseProductName"),
            recorder.recorded(),
            "Resolution must read the connection's metadata once and stop there.",
        )
    }

    @Test
    @DisplayName("Every engine decision is answered with no further database interaction at all")
    fun everyEngineDecisionIsAnsweredWithoutConsultingTheDatabaseAgain() {
        val recorder = CallRecorder()
        val connection = recordingConnection(recordingMetaData("H2", recorder), recorder)
        val resolutionCalls = listOf("getMetaData", "getDatabaseProductName")

        val resolved = Dialect.of(connection)
        assertEquals(Dialect.H2, resolved, "The connection's product must decide the engine.")
        assertEquals(resolutionCalls, recorder.recorded(), "Resolution reads the product name once.")

        // Exercise the whole decision surface — for the resolved engine and for every other one —
        // and hold on to the results so nothing can be optimised away as an unused expression.
        val answers = Dialect.entries.flatMap { dialect ->
            listOf<Any>(
                dialect.timestampStorage,
                dialect.orderingSortOrder,
                dialect.orderingNullsPosition,
                dialect.castsUnionNullPad,
                dialect.unionNullPad(),
                dialect.createdAtColumnType().storage,
                dialect.createdAtColumnType().notNullValueToDB(FIXED_INSTANT),
            )
        }
        assertEquals(
            Dialect.entries.size * 7,
            answers.size,
            "Every engine must answer all seven of the queried decisions without failing.",
        )
        assertEquals(
            resolutionCalls,
            recorder.recorded(),
            "Reading a decision must add no database interaction whatsoever: the four properties " +
                "are constants, the pad and the column type are value constructions, and binding " +
                "a timestamp is a pure conversion.",
        )
    }

    @Test
    @DisplayName("No member of the engine surface accepts a DataSource, so resolution cannot acquire a connection")
    fun noMemberOfTheEngineSurfaceAcceptsADataSource() {
        // A structural guarantee rather than a behavioural one, and it is the guarantee that makes
        // module initialization total: acquiring a connection is the host's business, and a
        // resolver that took a DataSource could open one at a moment when the application database
        // does not exist — during the release ahead-of-time sweep, for instance — and would bypass
        // the host's connection gate whenever it did.
        //
        // This inspects the PUBLIC API surface through `java.lang.Class`; it reaches into nothing
        // private, and it needs no reflection library.
        val offenders = listOf(
            Dialect::class.java,
            Dialect.Companion::class.java,
            BookmarkTimestampColumnType::class.java,
            BookmarkTimestampColumnType.Companion::class.java,
            // The offset-preserving mapping and the conversion rules it shares with the mapping
            // above are part of the same surface and are held to the same guarantee: the create
            // read-back must not become the one path that can reach for a connection.
            BookmarkCreatedAtOffsetColumnType::class.java,
            BookmarkCreatedAtOffsetColumnType.Companion::class.java,
            BookmarkTimestampConversion::class.java,
        ).flatMap { surface -> surface.methods.toList() }
            .filter { method ->
                method.parameterTypes.any { parameterType -> DataSource::class.java.isAssignableFrom(parameterType) }
            }
            .map { method -> "${method.declaringClass.simpleName}.${method.name}" }
            .sorted()

        assertEquals(
            emptyList(),
            offenders,
            "These members accept a DataSource. Engine resolution must be a function of something " +
                "the caller already holds — a product name, JDBC metadata, a connection, or a " +
                "resolved dialect — so that it can neither open a connection nor bypass the host's " +
                "connection gate.",
        )
    }

    private companion object {

        /**
         * One fixed instant, used everywhere a timestamp is needed.
         *
         * Chosen rather than generated: it is the exact value observed in a `POST /api/bookmark`
         * response from the retained implementation, six fractional digits and a `Z`, which is the
         * lexical form the differential suite compares. Parsed from text at class initialisation,
         * so the test JVM's clock, timezone and locale cannot influence it.
         */
        private val FIXED_INSTANT: Instant = Instant.parse("2026-08-22T23:55:00.594648Z")

        /** The canonical rendering of [FIXED_INSTANT]. Microsecond precision, `Z`, no offset. */
        private const val FIXED_INSTANT_RENDERED: String = "2026-08-22T23:55:00.594648Z"

        /**
         * A host zone two hours ahead of UTC, standing in for a JVM that is not at UTC.
         *
         * A fixed offset rather than a named zone such as `Europe/Berlin`, for two reasons. It needs
         * no time-zone database, so the test cannot fail on a JVM with a trimmed one; and it has no
         * daylight-saving transition, so the expected instants are a subtraction a reader can check
         * by hand rather than a lookup they have to trust.
         *
         * It has to be supplied explicitly because the gates cannot produce it: both the Clojure
         * aliases and the Gradle test tasks fix `-Duser.timezone=UTC`
         * (`backend/gradle.properties:58`), so `ZoneId.systemDefault()` is UTC under CI and a zone
         * defect is invisible there. Mutating the JVM default instead would be a process-wide side
         * effect shared with every other test on the same fork.
         */
        private val BERLIN: ZoneId = ZoneOffset.ofHours(2)
    }
}
