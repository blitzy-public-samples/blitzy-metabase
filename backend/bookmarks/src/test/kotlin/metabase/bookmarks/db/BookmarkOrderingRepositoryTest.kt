/*
 * Metabase Kotlin/JVM backend pilot — unit tests for the ordering-replacement INSERT.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf. What governs it is the plan
 * and one measurement:
 *
 *   `PUT /api/bookmark/ordering` used to ask the database for ONE `INSERT` PER SUBMITTED ELEMENT.
 *   Exposed 1.3.0's `BatchInsertBlockingExecutable` sets `isAlwaysBatch = true`, so
 *   `Table.batchInsert` executes every argument list separately: 1,000 PostgreSQL `INSERT`
 *   executions for a 1,000-element ordering, and 5,000 for 5,000, where the retained
 *   `save-ordering!` (`src/metabase/bookmarks/models/bookmark.clj:180-187`) issues exactly one
 *   multi-row `INSERT` at every size. The physical work grew with the list; the retained
 *   implementation's did not. This file is the assertion that it no longer does.
 *
 * ## Why these assertions can exist at all
 *
 * `:bookmarks:test` has NO JDBC driver, no connection pool, no mocking library and no Metabase
 * harness, and the build cannot acquire one — `backend/bookmarks/build.gradle.kts` declares none
 * and `backend/settings.gradle.kts` sets `FAIL_ON_PROJECT_REPOS`. A statement count is therefore
 * not observable here through a database, and asserting it through one would in any case measure
 * the driver rather than the module.
 *
 * So the statement *shape* is a value. `planOrderingInsertStatements` and `renderOrderingInsert`
 * are pure functions over rows and an injected identifier-quoting collaborator: they touch no
 * database, no dialect and no clock, and they return the SQL text and the ordered bind arguments
 * the repository then hands to `JdbcTransaction.exec(sql, args, StatementType.INSERT)`. Counting
 * the statements the plan contains is counting the executions the transaction will perform,
 * because `exec` builds a statement whose `isAlwaysBatch` is the `BlockingExecutable` default —
 * `false` — and therefore executes exactly once per call.
 *
 * Three constraints shape how the assertions are written, and all three come from Exposed's own
 * bytecode rather than from taste:
 *
 *   1. An Exposed `Expression` — and `Column` is one — renders itself in `toString`, `equals` AND
 *      `hashCode`, and rendering needs a live dialect. Columns are therefore compared by
 *      IDENTITY (`===`) and reported by their plain `name` property; they are never passed to
 *      `assertEquals`, never put in a `Set` or a `Map`, and never interpolated into a failure
 *      message.
 *   2. An Exposed `ColumnType` delegates `toString`, `equals` and `hashCode` to `sqlType()`,
 *      which also needs a live dialect. The argument list's column types are likewise compared by
 *      identity — which is precise as well as safe, since `Table.integer(...)` gives every column
 *      its own `IntegerColumnType` instance, so `user_id`'s type is not `item_id`'s.
 *   3. `Transaction.identity` needs a live transaction, which is exactly why the builder takes
 *      the quoting as a collaborator. The recording implementation below returns sentinel
 *      identifiers, so an assertion about identifiers is an assertion that the collaborator was
 *      CONSULTED — never that a hand-written literal appears in the SQL.
 *
 * ## What is deliberately NOT asserted here
 *
 * The two-transaction boundary, the committed delete surviving a failed insert, and the untranslated
 * constraint violation are properties of `replaceOrdering`'s orchestration against a live database.
 * They are unchanged by this work — the same two `transaction { }` blocks, in the same order, with
 * the same short-circuit between them — and they are exercised where a database exists. What is
 * asserted here instead is the invariant that made the change safe: the statement carries no
 * upsert, `IGNORE` or `ON CONFLICT` clause, so a violation still throws.
 *
 * `backend/bookmarks/PARITY.md` records this class the way it records `DialectTest`: it carries
 * none of the 36 ported assertions and must not be counted towards them. The retained suite never
 * asserted a statement count — the regression it guards against did not exist in Clojure — so
 * everything here is new coverage of a decision the port had to make explicit.
 */
package metabase.bookmarks.db

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for the ordering-replacement insert: its statement count, its arguments and its text.
 *
 * Every test is deterministic and hermetic: no wall clock, no random source, no sleep, no shared
 * state and no ordering dependence between methods. JUnit's default per-method lifecycle gives
 * each test its own instance, and every collaborator a test needs is built inside that test.
 */
class BookmarkOrderingRepositoryTest {

    // =================================================================================
    // The hermeticism harness: a recording identifier-quoting collaborator
    // =================================================================================

    /**
     * An [OrderingIdentifierQuoting] that records what it was asked for and answers with sentinels.
     *
     * Two properties make it the right instrument. It records, so "the builder renders identifiers
     * through the injected quoting" is assertable directly rather than inferred from a string that
     * happens to appear. And its answers are sentinels that no engine would ever produce, so an
     * assertion on the SQL text cannot accidentally pass against a spliced literal name: if the
     * builder ever wrote `bookmark_ordering` itself, the expected text below — which is assembled
     * from these same sentinels — would stop matching.
     *
     * Deliberately not thread-safe and deliberately not shared: one recorder is created inside the
     * test that uses it, and the code under test is synchronous.
     */
    private class RecordingIdentifierQuoting : OrderingIdentifierQuoting {

        /** Every table this was asked to quote, in call order. Compared by identity, never hashed. */
        val tableRequests: MutableList<Table> = ArrayList()

        /** Every column this was asked to quote, in call order. Compared by identity, never hashed. */
        val columnRequests: MutableList<Column<*>> = ArrayList()

        override fun table(table: Table): String {
            tableRequests.add(table)
            return "<<${table.tableName}>>"
        }

        override fun column(column: Column<*>): String {
            columnRequests.add(column)
            return "<<${column.name}>>"
        }
    }

    /** Builds [count] rows for one user, with distinct item ids so nothing collides by accident. */
    private fun rows(count: Int, userId: Int = 7, type: String = "card"): List<OrderingInsertRow> =
        List(count) { index -> OrderingInsertRow(userId = userId, type = type, itemId = 1_000 + index) }

    /** The number of `?` placeholders in [sql]. The insert binds every value, so this is its arity. */
    private fun placeholderCount(sql: String): Int = sql.count { it == '?' }

    /** The number of `VALUES` tuples in [sql] — one per row of the multi-row statement. */
    private fun tupleCount(sql: String): Int = Regex("\\(\\?, \\?, \\?, \\?\\)").findAll(sql).count()

    /** The four columns the insert names, in the order it names them. */
    private val expectedColumnNames = listOf("user_id", "type", "item_id", "ordering")

    // =================================================================================
    // 1. Statement count — the regression this file exists to prevent
    // =================================================================================

    /**
     * The size the retained implementation is compared at, and the sizes the QA measurement used.
     *
     * 1,000 and 5,000 are the two that failed before this change (1,000 and 5,000 PostgreSQL
     * `INSERT` executions against the retained one); 1, 6 and 100 are the golden-dataset and
     * medium sizes. All five are far below the per-statement budget, so all five must plan exactly
     * one statement — which is what makes the physical statement count independent of the
     * submitted list.
     */
    @Test
    @DisplayName("1.1 An ordering of 1, 6, 100, 1000 or 5000 elements plans exactly ONE INSERT")
    fun everyRealisticOrderingSizePlansOneStatement() {
        val quoting = RecordingIdentifierQuoting()

        listOf(1, 6, 100, 1_000, 5_000).forEach { size ->
            val statements = planOrderingInsertStatements(
                rows = rows(size),
                maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
                quoting = quoting,
            )

            assertEquals(
                1,
                statements.size,
                "An ordering of $size elements must be written with ONE multi-row INSERT, as " +
                    "`t2/insert!` over a sequence emits (bookmark.clj:185-187). More than one " +
                    "statement here is the N-INSERT regression returning: Exposed's `batchInsert` " +
                    "sets isAlwaysBatch = true and executed once per row.",
            )
            assertEquals(
                size,
                tupleCount(statements[0].sql),
                "The single statement must carry one VALUES tuple per submitted element, so $size " +
                    "elements means $size tuples. SQL was: ${statements[0].sql.take(200)}",
            )
            assertEquals(
                size * expectedColumnNames.size,
                placeholderCount(statements[0].sql),
                "Four columns are set per row, so a $size-element ordering binds " +
                    "${size * expectedColumnNames.size} parameters — every value bound, none " +
                    "interpolated.",
            )
        }
    }

    /**
     * The statement count grows with `ceil(n / budget)` and nothing else.
     *
     * Asserted at the boundary itself rather than only at realistic sizes, because the boundary is
     * the one place the count can change: 15,000 rows fill a statement exactly and 15,001 must
     * spill precisely one row into a second, not restart, not duplicate and not drop it.
     */
    @Test
    @DisplayName("1.2 The chunk boundary: 15000 rows plan 1 statement, 15001 plan 2 with the remainder")
    fun theChunkBoundarySpillsExactlyTheRemainder() {
        val quoting = RecordingIdentifierQuoting()

        val full = planOrderingInsertStatements(
            rows = rows(ORDERING_INSERT_MAX_ROWS_PER_STATEMENT),
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )
        assertEquals(
            1,
            full.size,
            "A list exactly the size of the per-statement budget must still be one statement: the " +
                "budget is a maximum, not a threshold that has been crossed.",
        )
        assertEquals(
            ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            tupleCount(full[0].sql),
            "All ${ORDERING_INSERT_MAX_ROWS_PER_STATEMENT} rows belong to the one statement.",
        )

        val spilled = planOrderingInsertStatements(
            rows = rows(ORDERING_INSERT_MAX_ROWS_PER_STATEMENT + 1),
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )
        assertEquals(
            2,
            spilled.size,
            "One row beyond the budget needs a second statement, and exactly one more — the phase " +
                "stays bounded at ceil(n / budget).",
        )
        assertEquals(
            ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            tupleCount(spilled[0].sql),
            "The first statement is filled to the budget before anything spills.",
        )
        assertEquals(
            1,
            tupleCount(spilled[1].sql),
            "The second statement carries the remainder — one row — and no more.",
        )
        assertEquals(
            (ORDERING_INSERT_MAX_ROWS_PER_STATEMENT + 1) * expectedColumnNames.size,
            spilled.sumOf { it.arguments.size },
            "Across the boundary every submitted row is still written exactly once: no row is " +
                "dropped into the gap and none is written twice.",
        )
    }

    /**
     * The budget itself, asserted as a value.
     *
     * A statement's parameter count is what the boundary exists for: PostgreSQL's and MySQL's
     * protocols address at most 65,535 parameters in one message, and four columns per row puts a
     * full statement at 60,000. This is the arithmetic behind the constant, kept executable so a
     * later reader cannot raise the constant without seeing what it is bounded by.
     */
    @Test
    @DisplayName("1.3 The per-statement budget keeps a full statement under the 65535-parameter ceiling")
    fun theBudgetStaysUnderTheProtocolParameterCeiling() {
        val parametersPerRow = expectedColumnNames.size
        val parametersInAFullStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT * parametersPerRow

        assertEquals(
            15_000,
            ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            "The documented budget is 15,000 rows per statement; the documentation and the constant " +
                "must not drift apart.",
        )
        assertTrue(
            parametersInAFullStatement < 65_535,
            "A full statement binds $parametersInAFullStatement parameters, which must stay under " +
                "the 65,535 a PostgreSQL or MySQL protocol message can address. Raising the row " +
                "budget above 16,383 would exceed it.",
        )
    }

    // =================================================================================
    // 2. The empty ordering — the delete is the whole operation
    // =================================================================================

    /**
     * An empty submitted ordering produces no `INSERT` at all — not an empty one, not a no-op one.
     *
     * `[]` is valid input (the request schema is a `:sequential`) and it means "I have no
     * ordering". Toucan issues no statement for an empty sequence, so neither does this: the plan
     * is empty, and because it is empty the quoting collaborator is never consulted, which is the
     * strongest available evidence that no statement was even rendered.
     */
    @Test
    @DisplayName("2.1 An empty ordering plans no INSERT and renders no identifier")
    fun anEmptyOrderingPlansNothing() {
        val quoting = RecordingIdentifierQuoting()

        val statements = planOrderingInsertStatements(
            rows = emptyList(),
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )

        assertTrue(
            statements.isEmpty(),
            "An empty ordering must produce no INSERT: the delete was the whole operation and the " +
                "endpoint answers 204. Planned ${statements.size} statement(s).",
        )
        assertTrue(
            quoting.tableRequests.isEmpty() && quoting.columnRequests.isEmpty(),
            "Nothing was rendered, so no identifier can have been requested. Table requests: " +
                "${quoting.tableRequests.size}, column requests: ${quoting.columnRequests.size}.",
        )
    }

    /**
     * A single chunk can never be empty, and the builder says so rather than emitting `VALUES` with
     * no tuple — which is a syntax error on every engine.
     *
     * This is the internal counterpart of the test above: the planner answers an empty ordering
     * with no statement, so the renderer is never reached with an empty chunk, and if it ever is
     * that is a bug in the caller rather than an empty ordering.
     */
    @Test
    @DisplayName("2.2 Rendering an empty chunk is refused rather than emitting an empty VALUES list")
    fun renderingAnEmptyChunkIsRefused() {
        val quoting = RecordingIdentifierQuoting()

        assertFailsWith<IllegalArgumentException> {
            renderOrderingInsert(rows = emptyList(), firstOrdering = 0, quoting = quoting)
        }
    }

    // =================================================================================
    // 3. Arguments: count, order and binding
    // =================================================================================

    /**
     * The argument list is `4 × rows` long and its order is the column list's order, repeated.
     *
     * Both halves matter. The count establishes that every value is bound rather than interpolated
     * — a statement that concatenated a value would be shorter by one argument and would also be
     * an injection surface. The order establishes that the arguments line up with the placeholders:
     * a list that bound `item_id` where the statement names `ordering` would insert plausible,
     * wrong rows and no constraint would catch it.
     *
     * Column types are compared by identity for the reason in the file header, and this is precise:
     * `Table.integer(...)` gives `user_id`, `item_id` and `ordering` three distinct
     * `IntegerColumnType` instances, so identity distinguishes the three `Int` columns from one
     * another.
     */
    @Test
    @DisplayName("3.1 Arguments are 4 x rows, in the column-list order, with each value bound by its own column type")
    fun argumentsMatchTheColumnListRowByRow() {
        val quoting = RecordingIdentifierQuoting()
        val submitted = listOf(
            OrderingInsertRow(userId = 42, type = "card", itemId = 101),
            OrderingInsertRow(userId = 42, type = "dashboard", itemId = 202),
            OrderingInsertRow(userId = 42, type = "collection", itemId = 303),
        )

        val statements = planOrderingInsertStatements(
            rows = submitted,
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )
        assertEquals(1, statements.size, "Three rows are one statement.")
        val arguments = statements[0].arguments

        assertEquals(
            submitted.size * expectedColumnNames.size,
            arguments.size,
            "Four columns per row, three rows: twelve bound parameters and no more.",
        )
        assertEquals(
            arguments.size,
            placeholderCount(statements[0].sql),
            "There must be exactly one argument per placeholder — a mismatch is a driver-level " +
                "failure at execution time rather than a wrong row, but it is a failure either way.",
        )

        submitted.forEachIndexed { index, row ->
            val base = index * expectedColumnNames.size

            assertTrue(
                arguments[base].first === BookmarkOrderingTable.userId.columnType,
                "Row $index must bind user_id first, matching the column list's first name.",
            )
            assertEquals(row.userId, arguments[base].second, "Row $index binds its owner id.")

            assertTrue(
                arguments[base + 1].first === BookmarkOrderingTable.type.columnType,
                "Row $index must bind `type` second, matching the column list.",
            )
            assertEquals(
                row.type,
                arguments[base + 1].second,
                "Row $index binds the lowercase wire type verbatim — case is what the list query's " +
                    "ordering join matches on (models/bookmark.clj:157-160).",
            )

            assertTrue(
                arguments[base + 2].first === BookmarkOrderingTable.itemId.columnType,
                "Row $index must bind item_id third, matching the column list.",
            )
            assertEquals(row.itemId, arguments[base + 2].second, "Row $index binds its item id.")

            assertTrue(
                arguments[base + 3].first === BookmarkOrderingTable.ordering.columnType,
                "Row $index must bind `ordering` fourth, matching the column list.",
            )
            assertEquals(
                index,
                arguments[base + 3].second,
                "Row $index takes its position from the list, zero-based (map-indexed at " +
                    "models/bookmark.clj:187).",
            )
        }
    }

    // =================================================================================
    // 4. Positions: zero-based, in list order, continuous across a chunk boundary
    // =================================================================================

    /**
     * `ordering` is the element's zero-based position in the submitted list — including across a
     * chunk boundary, where the obvious mistake is to restart at zero in the second statement.
     *
     * A small budget is used so the boundary is crossed twice without building a 30,001-element
     * list: the property under test is the position arithmetic, and it does not depend on the
     * budget's real value. The list is not sorted, deduplicated or renumbered, so the positions are
     * exactly `0 .. n-1` in submission order.
     */
    @Test
    @DisplayName("4.1 Positions are zero-based, follow input order, and continue across chunk boundaries")
    fun positionsAreZeroBasedAndContinuousAcrossChunks() {
        val quoting = RecordingIdentifierQuoting()
        val submitted = rows(7)

        val statements = planOrderingInsertStatements(
            rows = submitted,
            maxRowsPerStatement = 3,
            quoting = quoting,
        )

        assertEquals(
            3,
            statements.size,
            "Seven rows at three per statement is 3 + 3 + 1 statements — ceil(7 / 3).",
        )

        // Read the `ordering` argument out of every tuple of every statement, in execution order.
        val writtenPositions = statements.flatMap { statement ->
            statement.arguments
                .filterIndexed { index, _ -> index % expectedColumnNames.size == 3 }
                .map { it.second }
        }
        assertEquals(
            (0 until submitted.size).toList(),
            writtenPositions,
            "The positions written must be 0..6 in submission order: zero-based, one per element, " +
                "continuing across each chunk boundary rather than restarting at zero.",
        )

        // And the item ids must travel with their positions, in the same order.
        val writtenItemIds = statements.flatMap { statement ->
            statement.arguments
                .filterIndexed { index, _ -> index % expectedColumnNames.size == 2 }
                .map { it.second }
        }
        assertEquals(
            submitted.map { it.itemId },
            writtenItemIds,
            "Nothing sorts or reorders the list: the item ids must appear in submission order, so " +
                "position i really is the item the client put at position i.",
        )
    }

    /**
     * The submitted order is preserved verbatim, including when it is the reverse of anything
     * natural and including a repeated `(type, item_id)` pair.
     *
     * Both are fidelity properties rather than edge cases. The retained implementation renumbers
     * nothing, so a reversed list is stored reversed; and it de-duplicates nothing, so a repeated
     * pair reaches the database and is rejected by `unique_bookmark_user_id_type_item_id`. A
     * builder that quietly dropped the duplicate would delete that failure — the signal the
     * differential comparison reads.
     */
    @Test
    @DisplayName("4.2 A reversed list is stored reversed and a duplicated pair is not de-duplicated")
    fun submissionOrderAndDuplicatesSurviveVerbatim() {
        val quoting = RecordingIdentifierQuoting()
        val submitted = listOf(
            OrderingInsertRow(userId = 9, type = "card", itemId = 300),
            OrderingInsertRow(userId = 9, type = "card", itemId = 200),
            OrderingInsertRow(userId = 9, type = "card", itemId = 300),
        )

        val statements = planOrderingInsertStatements(
            rows = submitted,
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )
        assertEquals(1, statements.size, "Three rows are one statement.")

        val itemIdsWithPositions = statements[0].arguments
            .chunked(expectedColumnNames.size)
            .map { tuple -> tuple[2].second to tuple[3].second }

        assertEquals(
            listOf<Pair<Any?, Any?>>(300 to 0, 200 to 1, 300 to 2),
            itemIdsWithPositions,
            "Three rows must be written, in submission order, with the duplicate intact: the " +
                "unique constraint — not this builder — is what rejects it, exactly as today.",
        )
    }

    // =================================================================================
    // 5. Identifiers come from the collaborator, and the statement carries no upsert
    // =================================================================================

    /**
     * Every identifier in the statement is produced by the injected quoting, and the builder asks
     * for exactly the six it needs: the table once, and the four columns once each.
     *
     * This is asserted by recording the requests rather than by looking for a name in the SQL,
     * which is the distinction that makes the test meaningful: the schema is created with quoted
     * identifiers, which H2 folds to upper case and PostgreSQL to lower, so a hand-written literal
     * name would work on whichever engine its author happened to try and silently fail on the
     * others. Only `Transaction.identity` knows which spelling an engine wants, and the only way
     * the builder can reach it is through this collaborator.
     */
    @Test
    @DisplayName("5.1 The table and all four column identifiers are rendered through the injected quoting")
    fun identifiersAreRenderedThroughTheInjectedQuoting() {
        val quoting = RecordingIdentifierQuoting()

        val statements = planOrderingInsertStatements(
            rows = rows(2),
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        )
        assertEquals(1, statements.size, "Two rows are one statement.")

        assertEquals(
            1,
            quoting.tableRequests.size,
            "The table is named once per statement, in `INSERT INTO <table>`.",
        )
        assertTrue(
            quoting.tableRequests[0] === BookmarkOrderingTable,
            "The only table this statement may name is bookmark_ordering, and it must arrive as the " +
                "table object rather than as a string — this module mirrors the Liquibase-owned " +
                "schema and authors no identifier of its own.",
        )

        assertEquals(
            expectedColumnNames,
            quoting.columnRequests.map { it.name },
            "The four columns must be requested once each, in the order the column list names them.",
        )
        listOf(
            BookmarkOrderingTable.userId,
            BookmarkOrderingTable.type,
            BookmarkOrderingTable.itemId,
            BookmarkOrderingTable.ordering,
        ).forEachIndexed { index, column ->
            assertTrue(
                quoting.columnRequests[index] === column,
                "Requested column $index must be the column object off BookmarkOrderingTable, not " +
                    "an equally-named one from somewhere else.",
            )
        }

        // The sentinels the recorder returns are what actually reached the SQL — so the statement
        // is built from the collaborator's answers and from nothing else.
        assertEquals(
            "INSERT INTO <<bookmark_ordering>> " +
                "(<<user_id>>, <<type>>, <<item_id>>, <<ordering>>) VALUES (?, ?, ?, ?), (?, ?, ?, ?)",
            statements[0].sql,
            "The rendered statement must be assembled from the quoting's answers: one `INSERT INTO`, " +
                "the four-column list, and one placeholder tuple per row.",
        )
    }

    /**
     * The statement is a plain `INSERT`: no `ON CONFLICT`, no `INSERT IGNORE`, no
     * `ON DUPLICATE KEY UPDATE`, no `MERGE`.
     *
     * This is invariant 3 of the fidelity contract, and it is the one a "helpful" rewrite is most
     * likely to break while making the statement *look* more robust. A violation of
     * `unique_bookmark_user_id_type_item_id` or `unique_bookmark_user_id_ordering` must still
     * throw, uncaught and untranslated, because the retained implementation surfaces it and the
     * captured baselines are what the HTTP mapping was built from. Softening it here would delete
     * the signal rather than handle it.
     *
     * Asserted on the text because that is where an upsert clause would have to appear, and at
     * every size — a clause added only to the chunked path would be missed by a single-size test.
     */
    @Test
    @DisplayName("5.2 The statement carries no upsert, IGNORE or ON CONFLICT clause at any size")
    fun theStatementCarriesNoUpsertClause() {
        val quoting = RecordingIdentifierQuoting()
        val forbidden = listOf("ON CONFLICT", "IGNORE", "ON DUPLICATE", "MERGE", "REPLACE INTO", "RETURNING")

        listOf(1, 2, 10).forEach { size ->
            planOrderingInsertStatements(
                rows = rows(size),
                maxRowsPerStatement = 3,
                quoting = quoting,
            ).forEachIndexed { index, statement ->
                assertTrue(
                    statement.sql.startsWith("INSERT INTO "),
                    "Statement $index of the $size-row plan must be a plain INSERT. It was: " +
                        statement.sql.take(120),
                )
                forbidden.forEach { clause ->
                    assertFalse(
                        statement.sql.uppercase().contains(clause),
                        "Statement $index of the $size-row plan must not contain `$clause`: a " +
                            "unique-constraint violation has to throw exactly as it does today, and " +
                            "`RETURNING` is unavailable on MySQL and unnecessary here — the generated " +
                            "ids are never read. It was: ${statement.sql.take(120)}",
                    )
                }
            }
        }
    }

    /**
     * No submitted value reaches the SQL text — every one of them is a bind parameter.
     *
     * The type string is the interesting half: it is the only non-numeric value the statement
     * writes, so it is the only one that could be concatenated into the text without looking odd,
     * and doing so would be both a fidelity break (the retained implementation binds it) and an
     * injection surface, since `type` arrives from the request body.
     */
    @Test
    @DisplayName("5.3 No submitted value is interpolated into the SQL text")
    fun noValueIsInterpolatedIntoTheText() {
        val quoting = RecordingIdentifierQuoting()
        val submitted = listOf(
            OrderingInsertRow(userId = 4_242, type = "exploration", itemId = 987_654),
        )

        val sql = planOrderingInsertStatements(
            rows = submitted,
            maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
            quoting = quoting,
        ).single().sql

        listOf("exploration", "4242", "987654").forEach { value ->
            assertFalse(
                sql.contains(value),
                "`$value` was submitted by the caller and must be BOUND, not written into the " +
                    "statement. SQL was: $sql",
            )
        }
    }

    // =================================================================================
    // 6. Guard rails on the builder's own inputs
    // =================================================================================

    /**
     * A non-positive per-statement budget is refused rather than chunking forever.
     *
     * `chunked(0)` throws from the standard library and a negative budget is meaningless, so the
     * requirement is stated where it can be read — the value is a parameter precisely so the
     * boundary can be tested, and a parameter that can be passed can be passed wrongly.
     */
    @Test
    @DisplayName("6.1 A per-statement row budget below one is refused")
    fun aNonPositiveBudgetIsRefused() {
        val quoting = RecordingIdentifierQuoting()

        listOf(0, -1).forEach { budget ->
            assertFailsWith<IllegalArgumentException> {
                planOrderingInsertStatements(rows = rows(3), maxRowsPerStatement = budget, quoting = quoting)
            }
        }
    }

    /**
     * A negative first position is refused: `bookmark_ordering.ordering` is zero-based, and a
     * negative position would be stored rather than rejected by the database — the column takes
     * any 32-bit integer.
     */
    @Test
    @DisplayName("6.2 A negative first position is refused rather than stored")
    fun aNegativeFirstPositionIsRefused() {
        val quoting = RecordingIdentifierQuoting()

        assertFailsWith<IllegalArgumentException> {
            renderOrderingInsert(rows = rows(1), firstOrdering = -1, quoting = quoting)
        }
    }

    // =================================================================================
    // 7. The rendered text, printed for the record
    // =================================================================================

    /**
     * Renders a two-row and a three-row statement and prints both, so the exact SQL this module
     * issues is recoverable from the test report rather than only from a running database.
     *
     * The assertions are the same shape ones made above; the value added here is the artifact.
     * `build/test-results/test/TEST-metabase.bookmarks.db.BookmarkOrderingRepositoryTest.xml`
     * carries the printed text in its `system-out` element.
     */
    @Test
    @DisplayName("7.1 The rendered SQL, printed to the test report for the record")
    fun theRenderedSqlIsPrintedForTheRecord() {
        val quoting = RecordingIdentifierQuoting()

        listOf(2, 3).forEach { size ->
            val statement = planOrderingInsertStatements(
                rows = rows(size),
                maxRowsPerStatement = ORDERING_INSERT_MAX_ROWS_PER_STATEMENT,
                quoting = quoting,
            ).single()

            println("[$size rows] ${statement.sql}")
            println("[$size rows] arguments: ${statement.arguments.map { it.second }}")

            assertEquals(
                size,
                tupleCount(statement.sql),
                "The printed statement must be the one asserted elsewhere: $size tuples for $size rows.",
            )
        }
    }
}
