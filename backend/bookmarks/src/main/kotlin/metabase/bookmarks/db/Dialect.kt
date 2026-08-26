/*
 * Metabase Kotlin/JVM backend pilot — the `bookmarks` module.
 *
 * User-specified rules: `review_rules` reports "No user rules provided.", so no project rule
 * governs this file and nothing below is written on a rule's behalf. The binding constraints are
 * the plan's: the one-seam rule (no Clojure and no non-SPI compat reference, enforced on
 * bytecode), no schema authority (nothing here authors or executes DDL), lazy and total
 * resolution (no connection is opened, and class loading has no side effect), and semantic — not
 * textual — SQL fidelity.
 */
package metabase.bookmarks.db

import org.jetbrains.exposed.v1.core.Cast
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAccessor
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Where the position of `NULL` lands in the list query's primary sort, per engine.
 *
 * This is the *observable consequence* of [Dialect.orderingSortOrder], stated as data so that the
 * golden-dataset comparison can assert the expected row order per engine instead of re-deriving
 * it — and so that the MySQL correction documented on [Dialect.MYSQL] cannot be silently undone
 * by "fixing" one of the two properties without the other.
 */
public enum class NullsPosition {
    /** Rows whose `bookmark_ordering.ordering` is `NULL` sort before every ordered row. */
    FIRST,

    /** Rows whose `bookmark_ordering.ordering` is `NULL` sort after every ordered row. */
    LAST,
}

/**
 * How the application database physically stores the bookmark tables' `created_at` column.
 *
 * The split is Liquibase's, not this module's: `resources/liquibase.yaml:2-9` defines
 * `${timestamp_type}` as `timestamp with time zone` for `postgresql,h2` and `timestamp(6)` for
 * `mysql,mariadb`. That one property governs **all five** bookmark tables uniformly — the four
 * declared in the initialization scripts, plus `document_bookmark`
 * (`resources/migrations/057_update_migrations.yaml:346-355`) and `exploration_bookmark`
 * (`resources/migrations/064/20260519_exploration_bookmark.yaml:37-43`), both of which declare
 * `created_at` as `${timestamp_type}` as well. There is one `created_at` rule, not two.
 *
 * Confirmed against the three initialization scripts:
 *  - `resources/migrations/initialization/metabase_postgres.sql:98-103` —
 *    `created_at timestamp with time zone DEFAULT now() NOT NULL`
 *  - `resources/migrations/initialization/metabase_mysql.sql:68-79` —
 *    `` `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) `` — **no zone**
 *  - `resources/migrations/initialization/metabase_h2.sql:644-649` —
 *    `"CREATED_AT" TIMESTAMP WITH TIME ZONE DEFAULT LOCALTIMESTAMP ... NOT NULL`
 *
 * Note that H2's default expression is `LOCALTIMESTAMP` where PostgreSQL's is `now()`: a third
 * lexical rendering of the same intent. Nothing here depends on the default expression — the
 * differential suite captures the serialized form per engine rather than assuming one — but it is
 * recorded so a reader does not conclude that H2 and PostgreSQL are byte-identical merely because
 * they share a storage class.
 */
public enum class TimestampStorage {
    /** `timestamp with time zone`: the value carries its own offset. PostgreSQL and H2. */
    ZONED,

    /** `timestamp(6)`: a bare wall-clock reading with no offset. MySQL and MariaDB. */
    NAIVE,
}

/**
 * The application-database engine, and the **only** place in `backend/bookmarks` where an engine
 * branch may appear.
 *
 * This is the Strategy object of the plan's §0.4.5: it isolates the three engine-dependent
 * decisions the ported list query and table mappings need, and nothing else. If any other file in
 * this module grows a `when (engine)` or an `if (isPostgres)`, the branch belongs here instead.
 *
 * ## Why there are exactly three members
 *
 * The retained Clojure application asserts the permitted engine set as a precondition:
 * `src/metabase/app_db/connection.clj:79` requires the application database's type to be one of
 * `:h2`, `:mysql` or `:postgres`. MariaDB is already folded into `:mysql` upstream — the
 * application database's MySQL driver is in fact MariaDB Connector/J
 * (`src/metabase/app_db/spec.clj:57`) — so [MYSQL] covers both products and
 * [Companion.fromProductName] maps the `MariaDB` product name onto it. This mirrors the plan's
 * §0.4.2: "MariaDB is treated as MySQL throughout."
 *
 * ## Why the engine is not read from the retained application
 *
 * The Clojure original consults `(mdb/db-type)`, which dereferences a dynamic Var and reads a
 * field off a record instance. That is unreachable from here by design: this module carries no
 * dependency on the retained runtime and may not name one of its types, or a string naming one,
 * under any circumstance — the plan's one-seam rule, enforced on compiled bytecode and on source
 * string literals. The substitute is standard JDBC metadata, or the dialect Exposed has already
 * resolved for the connection in hand. See [Companion.of] and [Companion.current].
 *
 * ## Resolution is lazy and total
 *
 * Nothing here opens a connection, and no member takes a `DataSource`. Every resolver is a
 * function of something the caller already holds, so module initialization stays total: the entry
 * point is reachable from an unconditional top-level definition in the retained route map that is
 * evaluated during the release ahead-of-time sweep, when no database exists at all.
 *
 * The engine is also deliberately **not** memoised globally. One Spring context has to stay
 * correct across all three engines: the test alias rebinds the application database to an
 * in-memory H2 created after boot, and the continuous-integration matrix switches engine per job.
 * A cached engine would freeze the first one seen and then silently apply the wrong sort order and
 * the wrong NULL pad to every later one. Resolution is cheap — a metadata read, or a field read on
 * the current transaction — so it is performed at the point of use.
 *
 * ## A note on booleans, deliberately not branched here
 *
 * `resources/liquibase.yaml:36-44` splits `${boolean.type}` the same way it splits
 * `${timestamp_type}`: `boolean` on `postgresql,h2`, but **`bit(1)`** on `mysql,mariadb`
 * (corroborated by `resources/migrations/initialization/metabase_mysql.sql:104` and `:989`). The
 * list query reads five `archived` flags and `collection.is_remote_synced` through that type. No
 * boolean branch is added here on the assumption that Exposed's own boolean column type
 * round-trips a MySQL `bit(1)` correctly, because assuming otherwise would be equally
 * unverified — this is recorded as a known risk to be settled by the golden-dataset comparison
 * running on MySQL, not by guesswork. If that comparison shows a mismatch, the fix is a fourth
 * branch **in this file**, never an engine test in the table definitions.
 */
public enum class Dialect(
    /**
     * Storage class of `created_at` on this engine. Stated per member rather than derived from a
     * shared grouping: [POSTGRES] and [H2] agree here *and* on [orderingSortOrder], but they agree
     * for two unrelated reasons, and collapsing the two groupings would silently mis-answer for a
     * fourth engine that shared one and not the other.
     */
    public val timestampStorage: TimestampStorage,

    /**
     * Sort direction applied to `bookmark_ordering.ordering`, the list query's primary sort key.
     *
     * Ported from `src/metabase/bookmarks/models/bookmark.clj:172-177`, which selects
     * `:asc-nulls-last` for `:postgres` and `:h2` and plain `:asc` for `:mysql`. Exposed's
     * [SortOrder.ASC_NULLS_LAST] and [SortOrder.ASC] correspond one-to-one, so this branch needs
     * no custom expression — only the correct mapping.
     */
    public val orderingSortOrder: SortOrder,

    /**
     * Where `NULL` orderings actually land under [orderingSortOrder] on this engine — the
     * observable behaviour the port has to reproduce.
     */
    public val orderingNullsPosition: NullsPosition,

    /**
     * Whether the list query's `UNION ALL` NULL pads must be explicitly cast to an integer type.
     *
     * A plain discriminator exists alongside [unionNullPad] because it can be asserted with no
     * database: rendering an Exposed expression — including via `equals`, `hashCode` or
     * `toString`, all three of which build SQL — requires a live dialect, so a unit test cannot
     * compare two pads directly.
     */
    public val castsUnionNullPad: Boolean,
) {
    /**
     * PostgreSQL.
     *
     * The only engine whose `UNION ALL` NULL pads are cast, which is why
     * `src/metabase/bookmarks/models/bookmark.clj:74` binds `as-null` to an integer cast for this
     * engine and to a bare `NULL` for the other two.
     *
     * The mechanism, verified against a live server rather than assumed: PostgreSQL resolves a
     * union column's type from its branches, and a column with **no** typed branch resolves to
     * `text` — after which joining it to an integer fails outright with "operator does not exist:
     * text = integer". A cast fixes each branch's type locally, so resolution never depends on
     * what a sibling branch happens to project. H2 and MySQL do not need the help, and MySQL
     * rejects the `NULLS LAST` syntax entirely, which is the other half of why this engine set
     * needs a strategy at all.
     */
    POSTGRES(
        timestampStorage = TimestampStorage.ZONED,
        orderingSortOrder = SortOrder.ASC_NULLS_LAST,
        orderingNullsPosition = NullsPosition.LAST,
        castsUnionNullPad = true,
    ),

    /**
     * H2, the embedded engine the default application database and the test alias use.
     *
     * Groups with [POSTGRES] on both the sort order and the timestamp storage class, and with
     * [MYSQL] on neither — a coincidence of this particular engine set, not a rule.
     */
    H2(
        timestampStorage = TimestampStorage.ZONED,
        orderingSortOrder = SortOrder.ASC_NULLS_LAST,
        orderingNullsPosition = NullsPosition.LAST,
        castsUnionNullPad = false,
    ),

    /**
     * MySQL, and MariaDB with it.
     *
     * **Do not "fix" [orderingSortOrder] to `ASC_NULLS_LAST` here.** The Clojure original's own
     * inline comment at `src/metabase/bookmarks/models/bookmark.clj:173-174` claims that NULLS
     * LAST "is default behavior for MySQL anyway". That comment is wrong: MySQL sorts `NULL`
     * **first** under a plain `ASC`. Verified against a live server — `ORDER BY x ASC` over
     * `(1, NULL, 2)` returns `NULL, 1, 2` — and MySQL rejects the `NULLS LAST` syntax outright, so
     * a plain `ASC` is also the only thing it will accept. What the original *emits* is a plain
     * `ASC`, so what the original *observably produces* on MySQL is NULLs first, and fidelity means
     * reproducing the code's behaviour rather than the comment's intent. [orderingNullsPosition]
     * therefore records [NullsPosition.FIRST] for this engine, and the golden-dataset comparison
     * asserts that order as the expected one rather than tolerating it. Changing either property in
     * isolation would make the two disagree and break that assertion.
     */
    MYSQL(
        timestampStorage = TimestampStorage.NAIVE,
        orderingSortOrder = SortOrder.ASC,
        orderingNullsPosition = NullsPosition.FIRST,
        castsUnionNullPad = false,
    ),
    ;

    /**
     * The `NULL` pad each `UNION ALL` branch of the list query projects for the four item columns
     * it does not own.
     *
     * Ported from `src/metabase/bookmarks/models/bookmark.clj:74`, where `as-null` is an integer
     * cast on PostgreSQL and a bare `NULL` on H2 and MySQL. Each of the five branches projects the
     * same eight columns, with four of the five item-id columns NULL-padded
     * (`src/metabase/bookmarks/models/bookmark.clj:75-125`), so all four pads in a branch use this
     * expression.
     *
     * Built entirely with Exposed's expression API — [Cast] over [Op.nullOp] — so that identifier
     * and literal rendering stays inside Exposed's dialect machinery. No SQL text is assembled
     * here, and none should be: the fidelity requirement is semantic (identical rows, columns,
     * order and parameter binding), never textual, because two independent generators do not emit
     * identical text and the retained application already varies its own identifier quoting per
     * engine (`src/metabase/app_db/connection.clj:101-109`).
     *
     * A fresh instance is returned on every call rather than a shared constant: an Exposed column
     * type carries its nullability as mutable state, so a shared pad would be shared mutable state
     * across request threads. Expressions are cheap value objects, so this costs nothing
     * measurable. The [IntegerColumnType] names only the cast's target type — the value being cast
     * is unconditionally `NULL`.
     *
     * Constructing the pad needs no database. *Rendering* it does — [Cast] resolves the current
     * dialect's function provider when it writes itself into a query builder — which is exactly
     * the point at which a dialect is always available.
     *
     * @return an expression rendering `CAST(NULL AS <integer type>)` on [POSTGRES] and a bare
     *   `NULL` on [H2] and [MYSQL].
     */
    public fun unionNullPad(): Expression<Int?> =
        if (castsUnionNullPad) {
            // Exposed types an expression's column type as `IColumnType<T & Any>`, so the cast
            // target for a `Cast<Int?>` is the ordinary non-null integer type.
            Cast<Int?>(Op.nullOp<Int?>(), IntegerColumnType())
        } else {
            Op.nullOp()
        }

    /**
     * The column type to use for `created_at` when this engine is already known.
     *
     * Fixed to [timestampStorage], which makes it assertable with no database: a test can compare
     * [BookmarkTimestampColumnType.storage] across dialects without opening a connection. Table
     * definitions are class-initialised long before any engine is known, so they must use
     * [BookmarkTimestampColumnType.lateResolving] — or the [bookmarkCreatedAt] helper — instead.
     */
    public fun createdAtColumnType(): BookmarkTimestampColumnType =
        BookmarkTimestampColumnType.fixed(timestampStorage)

    /**
     * The engine resolvers.
     *
     * Every one is a function of something the caller already holds — a product name, JDBC
     * metadata, a connection, an Exposed dialect, or the transaction in scope — so none of them can
     * open a connection and none of them caches a result. See the note on [Dialect] for why both
     * properties matter.
     */
    public companion object {

        /** Product name prefix reported for PostgreSQL; also covers a bare `postgres`. */
        private const val POSTGRES_PRODUCT_PREFIX: String = "postgres"

        /** Product name prefix reported by H2. */
        private const val H2_PRODUCT_PREFIX: String = "h2"

        /** Product name prefix reported for MySQL. */
        private const val MYSQL_PRODUCT_PREFIX: String = "mysql"

        /**
         * Product name prefix reported for MariaDB, which folds onto [MYSQL] — see the note on
         * [Dialect] about `src/metabase/app_db/connection.clj:79`.
         */
        private const val MARIADB_PRODUCT_PREFIX: String = "mariadb"

        /**
         * Resolves an engine from a JDBC database product name.
         *
         * This is the single detection mechanism; every other resolver in this companion funnels
         * into it, which is why it takes a plain [String]: the branch is then assertable with no
         * driver, no connection pool and no mocking library, none of which this module's build
         * declares or is able to add.
         *
         * Matching is prefix-based and case-insensitive, normalised with [Locale.ROOT] so the
         * result cannot depend on the default locale — lower-casing `MariaDB` under a Turkish
         * locale would otherwise not match `mariadb`. Prefixes rather than exact equality because
         * a driver may append a qualifier to the product name; `postgres` covers both `PostgreSQL`
         * and a bare `postgres`.
         *
         * Conveniently, Exposed's own dialect names are the same four strings — `PostgreSQL`,
         * `H2`, `MySQL`, `MariaDB` — so [of] can fall back to this function for a dialect
         * implementation it does not recognise structurally.
         *
         * @param productName as reported by [DatabaseMetaData.getDatabaseProductName], or an
         *   Exposed dialect name.
         * @throws IllegalArgumentException if the product is blank or is not one of the three
         *   supported engines. Failing loudly is deliberate: defaulting to an engine would apply
         *   the wrong sort order and the wrong NULL pad with no error anywhere.
         */
        public fun fromProductName(productName: String): Dialect {
            val normalized = productName.trim().lowercase(Locale.ROOT)
            require(normalized.isNotEmpty()) {
                "Cannot resolve the application database engine: the reported product name is blank."
            }
            return when {
                normalized.startsWith(POSTGRES_PRODUCT_PREFIX) -> POSTGRES
                normalized.startsWith(H2_PRODUCT_PREFIX) -> H2
                normalized.startsWith(MYSQL_PRODUCT_PREFIX) -> MYSQL
                normalized.startsWith(MARIADB_PRODUCT_PREFIX) -> MYSQL
                else -> throw IllegalArgumentException(
                    "Unsupported application database product '$productName'. The bookmarks module " +
                        "supports exactly ${entries.joinToString { it.name }} — MariaDB is reported " +
                        "separately by its driver and maps onto ${MYSQL.name}.",
                )
            }
        }

        /**
         * Resolves an engine from JDBC metadata the caller already holds.
         *
         * @throws java.sql.SQLException propagated from the driver; never swallowed, because a
         *   metadata read that failed cannot be distinguished from an unsupported engine.
         * @throws IllegalStateException if the driver reports no product name at all.
         * @throws IllegalArgumentException if the product is not a supported engine.
         */
        public fun of(metaData: DatabaseMetaData): Dialect {
            val productName: String? = metaData.databaseProductName
            checkNotNull(productName) {
                "The JDBC driver reported no database product name, so the application database " +
                    "engine cannot be resolved."
            }
            return fromProductName(productName)
        }

        /**
         * Resolves an engine from a connection the caller already holds.
         *
         * Takes a [Connection] and never a `DataSource`: acquiring a connection is the host's
         * business, and a resolver that acquired one would make module initialization non-total
         * and would bypass the host's connection gate.
         */
        public fun of(connection: Connection): Dialect = of(connection.metaData)

        /**
         * Resolves an engine from the dialect Exposed has already determined for a connection.
         *
         * Structural rather than name-based, and the class hierarchy does the folding for us:
         * Exposed's `MariaDBDialect` extends `MysqlDialect`, so MariaDB satisfies the [MYSQL]
         * branch, and `PostgreSQLNGDialect` extends `PostgreSQLDialect`, so the alternative
         * PostgreSQL driver satisfies the [POSTGRES] branch. An implementation outside those three
         * hierarchies falls back to [fromProductName] over [DatabaseDialect.name], which throws
         * rather than guessing.
         */
        public fun of(exposedDialect: DatabaseDialect): Dialect = when (exposedDialect) {
            is PostgreSQLDialect -> POSTGRES
            is H2Dialect -> H2
            is MysqlDialect -> MYSQL
            else -> fromProductName(exposedDialect.name)
        }

        /**
         * Resolves the engine of the transaction currently in scope.
         *
         * Only legal inside an Exposed `transaction { }` block; outside one, Exposed's own
         * transaction manager raises. That exception is propagated unwrapped so the stack trace
         * points at the real cause rather than at this file.
         *
         * This is the resolver the late-binding column type uses, because a table definition holds
         * no connection of its own.
         */
        public fun current(): Dialect = of(currentDialect)
    }
}

/**
 * Classifies a failed statement as an integrity-constraint violation, portably across the three
 * supported application databases.
 *
 * ## Why this exists at all
 *
 * `BookmarkRepository.create` probes for an existing row and then inserts, and two simultaneous
 * `POST /api/bookmark/{model}/{id}` calls from the same user for the same item can both pass the
 * probe. One insert then wins and the other violates the table's `(user_id, <item>_id)` unique
 * constraint. Without this classification the driver's exception escapes as an unexpected failure
 * and the caller receives a `500` carrying the database's message, where the documented
 * duplicate-create contract is `400 "Bookmark already exists"` (AAP §0.4.2, §0.9.1.1). QA finding
 * **F9-1** measured exactly that. See [BookmarkRepository.create] for the recovery this predicate
 * gates, and for why translating the conflict is a knowing, narrow departure from the retained
 * implementation rather than an accident.
 *
 * ## Why SQLSTATE, and why the class rather than the code
 *
 * SQLSTATE class `23` is `integrity_constraint_violation` in the SQL standard, and all three engines
 * report it — verified against the drivers this repository pins rather than assumed:
 *
 *  - **H2** raises `JdbcSQLIntegrityConstraintViolationException` with SQLSTATE and error code
 *    `23505` for a unique-index violation, both when the conflicting row was already committed and
 *    when the insert first blocked on an uncommitted conflicting row and the other transaction then
 *    committed.
 *  - **PostgreSQL** raises `PSQLException` with SQLSTATE `23505` (`unique_violation`), which is not a
 *    subclass of [SQLIntegrityConstraintViolationException], which is why the subclass is
 *    not the primary test.
 *  - **MySQL and MariaDB** report SQLSTATE `23000` for a duplicate entry, so matching the full
 *    five-character code would recognise two engines and miss the third.
 *
 * Matching the **class** rather than a code list therefore covers all three engines with one rule,
 * and it covers a foreign-key (`23503`), not-null (`23502`) or check (`23514`) violation as well —
 * deliberately, because the recovery this gates does not assume *which* constraint failed: it
 * re-probes and only translates when the caller's own row is genuinely there.
 *
 * ## Constraint names are deliberately not consulted
 *
 * The seven relevant constraints are named differently per table and per engine
 * (`unique_card_bookmark_user_id_card_id`, `idx_document_bookmark_user_document_unique`, and H2's
 * generated index names among them), and an engine is free to render the message however it likes.
 * A name or message match would be five brittle patterns times three engines; the SQLSTATE is one
 * rule the standard defines.
 *
 * ## Why the whole chain is walked
 *
 * Exposed wraps a driver failure in `ExposedSQLException`, which is itself a [SQLException]
 * but whose own SQLSTATE is that of the wrapped cause only where the driver supplied one — and a
 * wrapper may report `null` or an empty state. The driver's own exception may in turn carry siblings
 * on [SQLException.getNextException] rather than on [Throwable.getCause], which is how a
 * batch failure is reported. So both chains are followed, and the first SQLSTATE that names class
 * `23` decides. Nothing here is Exposed-specific: no Exposed type is named, so the rule holds for a
 * failure raised anywhere between the DSL and the driver.
 *
 * ## Safety properties, both of which matter in a request path
 *
 *  - **Cycles cannot hang it.** Both chains can loop, and each in a different way. `initCause(this)`
 *    is rejected by the JDK, but a *mutual* cause cycle is not — `initCause` on two exceptions that
 *    already reference each other is permitted — and an override of [Throwable.getCause] returning
 *    `this` makes a direct self-loop, as does `setNextException(this)`, which the JDK accepts
 *    outright. So visited nodes are tracked by identity rather than trusted to terminate.
 *  - **Depth is bounded.** [MAX_CHAIN_DEPTH] caps the walk so a pathological chain cannot turn one
 *    failed insert into unbounded work on a request thread.
 *
 * The object is stateless and holds nothing: it is a pure function of the [Throwable] handed to it,
 * so it is safe on any thread and assertable with no database, which is where its unit coverage
 * lives (`BookmarkServiceTest`, section 8).
 */
public object SqlIntegrityViolations {

    /**
     * SQLSTATE class of `integrity_constraint_violation`.
     *
     * The class is the first two characters of the five-character state, so this is a prefix test:
     * `23505` on H2 and PostgreSQL, `23000` on MySQL and MariaDB, `23503` for a foreign key.
     */
    public const val INTEGRITY_CONSTRAINT_VIOLATION_CLASS: String = "23"

    /**
     * How many links of a cause or `nextException` chain are examined.
     *
     * Generous enough that no real driver chain reaches it — the deepest observed is three, driver
     * exception inside Exposed's wrapper inside nothing — and finite so that a pathological chain
     * cannot spin on a request thread.
     */
    public const val MAX_CHAIN_DEPTH: Int = 32

    /**
     * Whether [failure], or anything it wraps, is an integrity-constraint violation.
     *
     * Both link kinds are followed breadth-first from [failure]: [Throwable.cause] and
     * [SQLException.getNextException]. Visited nodes are tracked by **identity** — two distinct
     * exceptions are `equals` only if some subclass says so, whereas what has to be detected here is
     * the same *instance* reached twice — and at most [MAX_CHAIN_DEPTH] nodes are examined in total,
     * across both chains, so neither a cycle nor a pathological chain can spin on a request thread.
     *
     * @param failure the exception a statement raised. Any [Throwable] is accepted, including one
     *   carrying no [SQLException] at all, which simply answers `false`.
     * @return `true` if some [SQLException] in either chain reports SQLSTATE class
     *   [INTEGRITY_CONSTRAINT_VIOLATION_CLASS], or is a
     *   [SQLIntegrityConstraintViolationException] that reported no state at all — the subclass is a
     *   secondary test precisely because PostgreSQL's driver does not use it and a driver that does
     *   may leave the state unset. `false` for every other failure, so an unrelated error keeps
     *   whatever behaviour it has today.
     */
    public fun isIntegrityConstraintViolation(failure: Throwable): Boolean {
        val visited = IdentityHashMap<Throwable, Boolean>()
        val pending = ArrayDeque<Throwable>()
        pending.addLast(failure)
        var examined = 0
        while (pending.isNotEmpty() && examined < MAX_CHAIN_DEPTH) {
            val current = pending.removeFirst()
            if (visited.put(current, true) != null) {
                // Already examined: a cycle, or a node reachable by both link kinds.
                continue
            }
            examined++
            if (current is SQLException) {
                if (statesAnIntegrityViolation(current)) {
                    return true
                }
                current.nextException?.let(pending::addLast)
            }
            current.cause?.let(pending::addLast)
        }
        return false
    }

    /**
     * Whether one exception's own SQLSTATE names an integrity-constraint violation.
     *
     * A blank or absent state is not evidence of anything on its own — Exposed's wrapper does report
     * the driver's state for the failures observed, but a wrapper is entitled not to — so the
     * [SQLIntegrityConstraintViolationException] type is accepted as the answer in exactly that case,
     * and never in place of a state that says something else.
     */
    private fun statesAnIntegrityViolation(failure: SQLException): Boolean {
        val state = failure.sqlState
        return when {
            !state.isNullOrBlank() -> state.startsWith(INTEGRITY_CONSTRAINT_VIOLATION_CLASS)
            else -> failure is SQLIntegrityConstraintViolationException
        }
    }
}

/**
 * The retained stack's `created_at` conversion, in one place.
 *
 * This object owns every rule the two column types below apply, so that "how does the retained
 * implementation turn a `created_at` column into the value its JSON encoder sees?" has exactly one
 * answer in this module rather than one per mapping. The rules are not this module's invention;
 * each is a line of the retained application, and the citations are load-bearing.
 *
 * ## The retained rules, per engine
 *
 * `src/metabase/app_db/jdbc_protocols.clj:108-140` reads a result-set column by **JDBC type code**,
 * not by engine alone, and the engine only enters as a nested branch:
 *
 *  - **PostgreSQL** reports its `timestamp with time zone` column as `Types.TIMESTAMP` — the file's
 *    own comment at `:118-121` calls that a driver bug — with type *name* `timestamptz`, so the
 *    reader asks for [OffsetDateTime] (`:122-126`). PgJDBC normalises `timestamptz` to UTC when
 *    asked for that class, so the offset is always `Z`.
 *  - **MySQL and MariaDB** report the naive `timestamp(6)` as `Types.TIMESTAMP` with type name
 *    `TIMESTAMP`, so the reader asks for [LocalDateTime] and then converts it with
 *    `(t/with-offset-same-instant (t/offset-date-time t (t/zone-id)) (t/zone-offset 0))`
 *    (`:128-136`). Two things follow, and both were previously got wrong here: the wall clock is
 *    interpreted in the **JVM default zone** — `(t/zone-id)` with no argument is
 *    `ZoneId.systemDefault()` — and the result is an [OffsetDateTime] at offset **0**, so the
 *    rendering carries `Z`. It is *not* offset-free.
 *  - **H2** declares `created_at` as `TIMESTAMP WITH TIME ZONE`, which the driver reports as
 *    `Types.TIMESTAMP_WITH_TIMEZONE`, so the second method (`:138-140`) applies and asks for
 *    [OffsetDateTime]. H2 returns whatever offset was in force when the column's `LOCALTIMESTAMP`
 *    default fired, and the retained response renders that offset **verbatim** — `+02:00` stays
 *    `+02:00` and is not normalised to `Z`.
 *
 * The write direction is the mirror image (`src/metabase/app_db/jdbc_protocols.clj:27-60`): an
 * [Instant] becomes an [OffsetDateTime] at offset 0, and on MySQL that value is then shifted to the
 * JVM default zone's offset and bound as the equivalent [LocalDateTime]. So the zone a naive column
 * is *written* in is the same zone it is *read* in, which is what makes a round trip through a
 * `timestamp(6)` lossless. [driverValueFor] and [offsetDateTimeFromDB] preserve that symmetry.
 *
 * ## Why the zone is a parameter
 *
 * Every rule above that mentions a zone means `ZoneId.systemDefault()` in production, and
 * [hostZone] is the single place that reads it. It is threaded as an argument rather than read at
 * the point of use so that a test can pin a non-UTC zone and observe the conversion, which is
 * otherwise impossible: the backend fixes `-Duser.timezone=UTC` for both the Clojure aliases and
 * the Gradle test tasks (`backend/gradle.properties:58`), so under the gates
 * `ZoneId.systemDefault()` is always UTC and a zone bug is invisible. Mutating the JVM's default
 * zone in a test instead would be a global side effect shared with every other test on the same
 * fork, so it is not an option.
 */
public object BookmarkTimestampConversion {

    /**
     * The offset a [TimestampStorage.NAIVE] reading is rendered at: UTC, always.
     *
     * This is `(t/zone-offset 0)` in `src/metabase/app_db/jdbc_protocols.clj:135` — the offset the
     * retained conversion shifts a MySQL wall clock to once it has interpreted it. It is *not* the
     * zone the wall clock is interpreted in; that is [hostZone], and conflating the two is exactly
     * the defect this constant's name exists to prevent.
     */
    public val NAIVE_RENDER_OFFSET: ZoneOffset = ZoneOffset.UTC

    /**
     * The zone a zoneless reading is interpreted in, and the zone a naive column is written in.
     *
     * `(t/zone-id)` with no argument (`src/metabase/app_db/jdbc_protocols.clj:134`, `:54`) is
     * `ZoneId.systemDefault()`. Read per call rather than captured once, because the JVM default
     * zone is mutable process state and a cached copy would silently disagree with the retained
     * implementation the moment anything changed it.
     */
    public fun hostZone(): ZoneId = ZoneId.systemDefault()

    /**
     * Reads the column from the driver in the shape the retained implementation asks for.
     *
     * A typed accessor, exactly as `read-column` uses: [OffsetDateTime] for an offset-carrying
     * column and [LocalDateTime] for a naive one. This matters for the zoned case and is the reason
     * H2's offset survives at all — an untyped `getObject` yields a `java.sql.Timestamp` on some
     * drivers, which carries the right instant but has nowhere to keep the offset, so the value
     * would arrive already flattened to UTC and no later code could recover it.
     *
     * There is deliberately **no** fallback to the untyped accessor. A driver that cannot satisfy
     * this request would fail the retained implementation identically, and a silent fallback would
     * reintroduce precisely the offset loss this method exists to prevent — quietly, on one engine,
     * in a value the parity gate compares.
     *
     * @param row the current result row, as Exposed's driver-neutral view of it.
     * @param index the 1-based column position within the select list.
     * @param storage the storage class of the column being read, which decides the requested class.
     * @return the driver's value, or `null` for a SQL `NULL`. The bookmark columns are `NOT NULL` on
     *   all three engines, so `null` cannot occur for them; it is propagated rather than rejected
     *   because rejecting it is Exposed's job and it does it with a better message.
     */
    public fun readFromDriver(row: RowApi, index: Int, storage: TimestampStorage): Any? =
        when (storage) {
            TimestampStorage.ZONED -> row.getObject(index, OffsetDateTime::class.java)
            TimestampStorage.NAIVE -> row.getObject(index, LocalDateTime::class.java)
        }

    /**
     * Converts a driver reading into the offset-carrying value the retained response renders.
     *
     * [TimestampStorage.ZONED] keeps the offset the driver reported, because that is what the
     * retained implementation hands to its JSON encoder. [TimestampStorage.NAIVE] interprets the
     * wall clock in [hostZone] and then shifts to [NAIVE_RENDER_OFFSET], reproducing
     * `with-offset-same-instant` over `offset-date-time`.
     *
     * Every JDBC shape the three supported drivers are known to return is handled explicitly, and
     * anything else raises: silently coercing an unexpected type is how a wrong timestamp reaches a
     * response body with nothing in the log to explain it.
     *
     * @param value the driver's non-null reading.
     * @param storage the column's storage class.
     * @param hostZone the zone a zoneless reading is interpreted in; defaults to [hostZone].
     * @return the instant and the offset the retained implementation would render, together.
     * @throws IllegalArgumentException if the value is not a timestamp this mapping understands, or
     *   is text that is not a parseable timestamp. The failure names the runtime type so the driver
     *   responsible is identifiable from the message alone.
     */
    public fun offsetDateTimeFromDB(
        value: Any,
        storage: TimestampStorage,
        hostZone: ZoneId = hostZone(),
    ): OffsetDateTime = when (storage) {
        TimestampStorage.ZONED -> zonedReading(value, hostZone)
        TimestampStorage.NAIVE -> zonedReading(value, hostZone).withOffsetSameInstant(NAIVE_RENDER_OFFSET)
    }

    /**
     * The same conversion as [offsetDateTimeFromDB], reduced to the instant alone.
     *
     * Used where the offset is genuinely not needed — the list query projects `created_at` only so
     * that its `ORDER BY` has something to sort on, and drops it before the response
     * (`src/metabase/bookmarks/models/bookmark.clj:68-70`) — so that such a caller is not obliged to
     * carry a value it will discard.
     */
    public fun instantFromDB(
        value: Any,
        storage: TimestampStorage,
        hostZone: ZoneId = hostZone(),
    ): Instant = offsetDateTimeFromDB(value, storage, hostZone).toInstant()

    /**
     * Binds an instant in the shape this engine's column expects, mirroring
     * `src/metabase/app_db/jdbc_protocols.clj:27-60`.
     *
     * [TimestampStorage.ZONED] receives an [OffsetDateTime] at offset 0, so the offset travels with
     * the value and the driver performs no zone guesswork. [TimestampStorage.NAIVE] receives a
     * [LocalDateTime] in [hostZone] — **not** at UTC — which is what keeps the write symmetric with
     * [offsetDateTimeFromDB]'s naive branch: a value written here and read back there yields the
     * instant it started as, on any host zone.
     */
    public fun driverValueFor(
        value: Instant,
        storage: TimestampStorage,
        hostZone: ZoneId = hostZone(),
    ): Any = when (storage) {
        TimestampStorage.ZONED -> OffsetDateTime.ofInstant(value, NAIVE_RENDER_OFFSET)
        TimestampStorage.NAIVE -> LocalDateTime.ofInstant(value, hostZone)
    }

    /**
     * Normalises a driver reading into an [OffsetDateTime], keeping whatever offset it carried.
     *
     * Handled in order of specificity:
     *  - [OffsetDateTime] — what the typed accessor returns for a zoned column on H2 and
     *    PostgreSQL. Kept verbatim, offset included; this single line is what preserves H2's
     *    non-UTC offset.
     *  - [ZonedDateTime] — accepted for completeness; reduced to the offset in force at its instant.
     *  - [Instant] — absolute already, and has no offset of its own, so UTC is the only rendering.
     *  - [Timestamp] — the untyped shape of a JDBC timestamp. `toLocalDateTime` recovers the wall
     *    clock the driver read and it is then interpreted in [hostZone], which is the same
     *    arithmetic the driver itself performed and therefore loses nothing; going through the wall
     *    clock rather than `toInstant` is what lets [hostZone] mean something to a caller that
     *    supplies one.
     *  - [LocalDateTime] — a genuinely zoneless reading, interpreted in [hostZone]. Unreachable for
     *    a zoned column through [readFromDriver], which asks for an [OffsetDateTime] there; handled
     *    anyway so that no shape is mishandled if a caller supplies a value some other way.
     *  - [CharSequence] — some drivers render a timestamp as text; parsed rather than rejected.
     *  - any other [TemporalAccessor] — a generic last resort for a JSR-310 value carrying an
     *    instant, which by definition has no offset to keep, so UTC.
     */
    private fun zonedReading(value: Any, hostZone: ZoneId): OffsetDateTime = when (value) {
        is OffsetDateTime -> value
        is ZonedDateTime -> value.toOffsetDateTime()
        is Instant -> value.atOffset(ZoneOffset.UTC)
        is Timestamp -> value.toLocalDateTime().atZone(hostZone).toOffsetDateTime()
        is LocalDateTime -> value.atZone(hostZone).toOffsetDateTime()
        is CharSequence -> parseReading(value.toString(), hostZone)
        is TemporalAccessor -> fromTemporal(value).atOffset(ZoneOffset.UTC)
        else -> throw IllegalArgumentException(
            "Cannot read a bookmark timestamp from a ${value.javaClass.name}; expected a JDBC " +
                "timestamp or a java.time value carrying an instant.",
        )
    }

    /**
     * Parses text produced by a driver that renders timestamps rather than returning objects.
     *
     * Three forms are tried in decreasing specificity, and only [DateTimeParseException] is treated
     * as "try the next form" — every other failure propagates. An offset-carrying form keeps its
     * offset, an instant renders at UTC, and a zoneless form is interpreted in [hostZone], so the
     * result of each is exactly what the equivalent object shape would have produced.
     */
    private fun parseReading(text: String, hostZone: ZoneId): OffsetDateTime {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Cannot read a bookmark timestamp from an empty string." }
        // A rendered timestamp separates date from time with a space where ISO-8601 uses `T`.
        val isoText = trimmed.replaceFirst(' ', 'T')
        // `2026-08-22T23:55:00.594648+00:00` — an offset-carrying rendering, whose offset is kept.
        return parsedOrNull { OffsetDateTime.parse(isoText) }
            // `2026-08-22T23:55:00.594648Z` — the canonical instant rendering, which renders at UTC.
            ?: parsedOrNull { Instant.parse(isoText) }?.atOffset(ZoneOffset.UTC)
            // `2026-08-22T23:55:00.594648` — a zoneless rendering, interpreted in the host zone.
            ?: parsedOrNull { LocalDateTime.parse(isoText) }?.atZone(hostZone)?.toOffsetDateTime()
            ?: throw IllegalArgumentException(
                "Cannot read a bookmark timestamp from '$text': it is neither an offset timestamp, " +
                    "an instant, nor a zoneless timestamp.",
            )
    }

    /**
     * Runs [parse] and answers `null` when the text is simply not in the form [parse] reads.
     *
     * One helper for all three forms rather than one per form, so the rule that distinguishes "not
     * this form" from "something is wrong" is stated once: only [DateTimeParseException] becomes
     * `null`, and every other failure propagates. A `DateTimeException` from a well-formed but
     * impossible value, for instance, is a real error and must not be read as a parse miss and
     * silently retried against the next form.
     */
    private fun <T> parsedOrNull(parse: () -> T): T? =
        try {
            parse()
        } catch (ignored: DateTimeParseException) {
            null
        }

    /** Last-resort extraction for a JSR-310 value not matched by name above. */
    private fun fromTemporal(value: TemporalAccessor): Instant =
        try {
            Instant.from(value)
        } catch (cause: DateTimeException) {
            throw IllegalArgumentException(
                "Cannot read a bookmark timestamp from a ${value.javaClass.name}: it carries no " +
                    "instant.",
                cause,
            )
        }
}

/**
 * The bookmark tables' `created_at` column, reduced to a single canonical instant on every engine.
 *
 * ## Why a custom type rather than one of Exposed's
 *
 * The column is not one shape. On PostgreSQL and H2 it is `timestamp with time zone`; on MySQL and
 * MariaDB it is a naive `timestamp(6)` — see [TimestampStorage] for the Liquibase property and the
 * three initialization scripts that prove it. Exposed's own timestamp types each commit to one of
 * those shapes at construction time, whereas an Exposed `Table` object is class-initialised long
 * before any engine is known. So the engine question has to be asked at read and write time, which
 * is what [lateResolving] does.
 *
 * ## Canonical representation, and what it deliberately discards
 *
 * Every read normalises to [java.time.Instant] regardless of what the driver hands back, which is
 * the "single instant representation" the plan's §0.4.2 requires before comparison and the
 * canonicalization the golden-dataset comparison relies on.
 *
 * An [Instant] cannot carry an offset, so this mapping is *lossy in exactly one respect*: it drops
 * the offset the driver reported. That is correct for the one production reader it has — the list
 * query projects `created_at` only so that its `ORDER BY` has a column to sort on and drops it
 * before the response (`src/metabase/bookmarks/models/bookmark.clj:68-70`) — and it is why the
 * create endpoint's read-back does **not** use this mapping. That path needs the offset the
 * retained response renders, so it reads the same physical column through
 * [BookmarkCreatedAtOffsetColumnType] instead; see [preservingDriverOffset]. Do not "simplify" the
 * read-back onto this type: doing so would render H2's non-UTC offset as `Z` and reintroduce the
 * divergence [BookmarkTimestampConversion] documents.
 *
 * Note also that [Instant.toString] is *not* the retained lexical form. It groups the fractional
 * second in threes, where the retained encoder's `:iso-offset-date-time`
 * (`src/metabase/util/date_2.clj:59-67`) emits the minimum number of digits — so `.5` where
 * `Instant.toString` writes `.500`. Rendering belongs to the service, which uses the ISO formatter
 * the retained encoder uses; nothing here renders a response value.
 *
 * ## No schema authority
 *
 * [sqlType] exists because Exposed's column-type contract requires it, and it delegates to the
 * current dialect's data type provider rather than stating any DDL of its own. This module never
 * creates, alters or drops anything: the schema is Liquibase's, and no code path here reaches a
 * schema utility.
 *
 * ## Writes
 *
 * In production this type is read-only. `created_at` is a database default on all three engines
 * (`DEFAULT now()`, `DEFAULT CURRENT_TIMESTAMP(6)`, `DEFAULT LOCALTIMESTAMP`), the create endpoint
 * inserts without it (`src/metabase/bookmarks/api.clj:58`), and the ordering replacement writes
 * `bookmark_ordering`, which has no `created_at` column at all
 * (`src/metabase/bookmarks/models/bookmark.clj:180-187`). The write path is nonetheless
 * implemented in full, for test fixtures that seed explicit timestamps and so that no method here
 * is a stub. It delegates to [BookmarkTimestampConversion.driverValueFor], which binds an
 * offset-carrying value on a [TimestampStorage.ZONED] engine and, on a [TimestampStorage.NAIVE]
 * one, the wall clock **in the host zone** — the same zone the read interprets, so a round trip
 * through a naive column is lossless on any host rather than only on a UTC one.
 *
 * Instances are immutable apart from the `nullable` flag Exposed itself owns, and the resolver is
 * invoked per call, so an instance is safe to share across request threads.
 */
public class BookmarkTimestampColumnType private constructor(
    private val storageResolver: () -> TimestampStorage,
) : ColumnType<Instant>() {

    /**
     * The storage class in force for the *current* call.
     *
     * For a [fixed] instance this is a constant and needs no database. For a [lateResolving] one it
     * resolves the engine of the transaction in scope and is therefore only legal inside one.
     */
    public val storage: TimestampStorage
        get() = storageResolver()

    /**
     * The column's SQL type, delegated to the current dialect's data type provider.
     *
     * Required by Exposed's column-type contract; used when rendering a cast or a data-definition
     * fragment. Nothing in this module renders either, so in practice this is diagnostic output.
     * It deliberately restates no DDL of its own: the schema is Liquibase's.
     */
    override fun sqlType(): String = bookmarkTimestampSqlType(storage)

    /**
     * Normalises whatever the driver produced into a [java.time.Instant].
     *
     * The rules and the shapes handled are [BookmarkTimestampConversion]'s; this method only
     * discards the offset, for the reason the class documentation gives.
     *
     * Note that this type deliberately does **not** override `readObject`, so the driver is asked
     * for the column untyped. The one production reader is the list query's `ORDER BY` projection,
     * which the engine sorts and this module discards, and a typed accessor over a `UNION` branch
     * would change how that query touches the driver for no observable benefit. The read-back path,
     * where the shape does matter, uses [BookmarkCreatedAtOffsetColumnType], which does override it.
     *
     * @throws IllegalArgumentException if the value is not a timestamp this mapping understands, or
     *   is text that is not a parseable timestamp.
     */
    override fun valueFromDB(value: Any): Instant =
        BookmarkTimestampConversion.instantFromDB(value, storage)

    /**
     * Binds an instant in the shape this engine's column expects — see
     * [BookmarkTimestampConversion.driverValueFor], which owns the rule and its symmetry with the
     * read direction.
     */
    override fun notNullValueToDB(value: Instant): Any =
        BookmarkTimestampConversion.driverValueFor(value, storage)

    /**
     * Renders an instant as a quoted SQL literal, for the paths where Exposed inlines a value
     * instead of binding it — an unprepared statement, or a logged query.
     *
     * A space separator and a fixed six-digit fraction are used because that form is accepted by
     * all three engines and matches the microsecond precision the columns declare. On a naive engine
     * the wall clock is expressed in the host zone, matching what [notNullValueToDB] would bind, so
     * a logged statement and an executed one cannot disagree.
     */
    override fun nonNullValueToString(value: Instant): String =
        bookmarkTimestampLiteral(value, storage)

    /**
     * The literal form used where a default value would be rendered. Identical to
     * [nonNullValueToString]: this module never authors a default, and the two forms differing
     * would only invite the conclusion that it does.
     */
    override fun nonNullValueAsDefaultString(value: Instant): String = nonNullValueToString(value)

    /**
     * The two factories.
     *
     * The constructor is private so that a caller has to choose, explicitly, between a mapping
     * pinned to one engine and one that resolves per call — the distinction that decides whether
     * the type is usable in a class-initialised table definition.
     */
    public companion object {

        /**
         * A column type pinned to one storage class.
         *
         * Use where the engine is already known — most usefully in a unit test, which can then
         * compare [storage] across dialects with no database in reach.
         */
        public fun fixed(storage: TimestampStorage): BookmarkTimestampColumnType =
            BookmarkTimestampColumnType { storage }

        /**
         * A column type that asks [Dialect.current] on every read and write.
         *
         * This is the variant table definitions need. Its resolver runs inside the transaction that
         * is reading or writing, so one set of table objects stays correct across H2, PostgreSQL and
         * MySQL — including when the application database is rebound after the Spring context has
         * already started, which the test harness does routinely.
         */
        public fun lateResolving(): BookmarkTimestampColumnType =
            BookmarkTimestampColumnType { Dialect.current().timestampStorage }
    }
}

/**
 * The bookmark tables' `created_at` column, mapped to the offset-carrying value the retained
 * response renders.
 *
 * ## Why this exists alongside [BookmarkTimestampColumnType]
 *
 * `POST /api/bookmark/{model}/{id}` returns the raw inserted row
 * (`src/metabase/bookmarks/api.clj:58`), and its `created_at` is serialized by the retained JSON
 * encoder from whatever `java.time` value the driver produced
 * (`src/metabase/server/middleware/json.clj:26`). On H2 that value carries the offset in force when
 * the column's `LOCALTIMESTAMP` default fired, and the retained response renders that offset
 * verbatim. An [Instant] cannot hold it, so a mapping that normalises to one — which is the right
 * mapping for the list query, and the only mapping the table object can expose while the list query
 * reads it as `Column<Instant>` — cannot serve this path.
 *
 * This type is therefore the read mapping for that one path, reached through
 * [preservingDriverOffset] rather than by registering a second column: two columns of the same name
 * on one `Table` would both land in `selectAll()` and in every generated `INSERT`, which is a defect
 * waiting to happen rather than a mapping.
 *
 * ## Reads are typed
 *
 * Unlike [BookmarkTimestampColumnType] this type overrides [readObject], because the offset only
 * survives if the driver is asked for an [OffsetDateTime] the way
 * `src/metabase/app_db/jdbc_protocols.clj:122-140` asks for one. See
 * [BookmarkTimestampConversion.readFromDriver] for why there is no untyped fallback.
 *
 * Instances are immutable apart from the `nullable` flag Exposed itself owns, and the resolver is
 * invoked per call, so an instance is safe to share across request threads.
 */
public class BookmarkCreatedAtOffsetColumnType private constructor(
    private val storageResolver: () -> TimestampStorage,
) : ColumnType<OffsetDateTime>() {

    /**
     * The storage class in force for the *current* call, with the same two-variant meaning as
     * [BookmarkTimestampColumnType.storage].
     */
    public val storage: TimestampStorage
        get() = storageResolver()

    /**
     * The column's SQL type, delegated to the current dialect's data type provider — identical to
     * [BookmarkTimestampColumnType.sqlType], because it is the same physical column.
     */
    override fun sqlType(): String = bookmarkTimestampSqlType(storage)

    /**
     * Asks the driver for the column in the class the retained reader asks for.
     *
     * @param rs the current result row, as Exposed's driver-neutral view of it.
     * @param index the 1-based column position within the select list.
     */
    override fun readObject(rs: RowApi, index: Int): Any? =
        BookmarkTimestampConversion.readFromDriver(rs, index, storage)

    /**
     * Converts the driver's reading into the value the retained response renders, keeping the
     * offset on a zoned engine and shifting a naive wall clock to UTC — see
     * [BookmarkTimestampConversion.offsetDateTimeFromDB].
     *
     * @throws IllegalArgumentException if the value is not a timestamp this mapping understands, or
     *   is text that is not a parseable timestamp.
     */
    override fun valueFromDB(value: Any): OffsetDateTime =
        BookmarkTimestampConversion.offsetDateTimeFromDB(value, storage)

    /**
     * Binds the value's instant in the shape this engine's column expects.
     *
     * The offset is not bound, because neither column shape can store one that differs from the
     * value's instant: a zoned column receives offset 0 and a naive column receives the host zone's
     * wall clock, exactly as [BookmarkTimestampColumnType.notNullValueToDB] does. This path exists
     * for completeness — nothing in this module writes `created_at` in production — and it is
     * implemented rather than stubbed so that a fixture that seeds through this mapping round-trips.
     */
    override fun notNullValueToDB(value: OffsetDateTime): Any =
        BookmarkTimestampConversion.driverValueFor(value.toInstant(), storage)

    /** The SQL literal form, identical to [BookmarkTimestampColumnType.nonNullValueToString]. */
    override fun nonNullValueToString(value: OffsetDateTime): String =
        bookmarkTimestampLiteral(value.toInstant(), storage)

    /** Identical to [nonNullValueToString], for the reason stated on the sibling mapping. */
    override fun nonNullValueAsDefaultString(value: OffsetDateTime): String =
        nonNullValueToString(value)

    /** The same two factories, with the same meaning, as [BookmarkTimestampColumnType]. */
    public companion object {

        /** A mapping pinned to one storage class; needs no database. */
        public fun fixed(storage: TimestampStorage): BookmarkCreatedAtOffsetColumnType =
            BookmarkCreatedAtOffsetColumnType { storage }

        /** A mapping that asks [Dialect.current] per call; legal only inside a transaction. */
        public fun lateResolving(): BookmarkCreatedAtOffsetColumnType =
            BookmarkCreatedAtOffsetColumnType { Dialect.current().timestampStorage }
    }
}

/**
 * The same physical column as [source], read through an offset-preserving mapping.
 *
 * Renders exactly what [source] renders — it delegates its own rendering to it — so it is the same
 * column to the engine and differs only in how the driver's reading is interpreted on the way back.
 *
 * ## One of the two, never both, in a single select list
 *
 * Exposed compares expressions by their rendered SQL: `Expression.equals` is defined over
 * `toString()`, and a `ResultRow`'s column index is keyed by expression. Since this expression
 * renders the same text as [source], the two are indistinguishable as keys, and a select list
 * containing both would collapse to one index and read one of them out of the wrong position.
 * Callers therefore select this expression *instead of* the column, never as well as it — which is
 * what `BookmarkRepository.create`'s explicit projection does, and the reason it does not use
 * `selectAll()`.
 */
public class BookmarkCreatedAtWithOffset(
    private val source: Column<Instant>,
    override val columnType: IColumnType<OffsetDateTime>,
) : ExpressionWithColumnType<OffsetDateTime>() {

    /** Delegates to the column, so the rendered SQL is the column's own qualified identifier. */
    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        source.toQueryBuilder(queryBuilder)
    }
}

/**
 * Reads this `created_at` column with the offset the driver reported, rather than as a bare instant.
 *
 * The one caller is the create endpoint's read-back. See [BookmarkCreatedAtOffsetColumnType] for
 * why the offset matters there and nowhere else, and [BookmarkCreatedAtWithOffset] for why the
 * result must replace the column in a select list rather than accompany it.
 */
public fun Column<Instant>.preservingDriverOffset(): ExpressionWithColumnType<OffsetDateTime> =
    BookmarkCreatedAtWithOffset(this, BookmarkCreatedAtOffsetColumnType.lateResolving())

/**
 * The SQL type of a `created_at` column of the given storage class, from the current dialect's own
 * data type provider.
 *
 * Shared by the two mappings above so that the same physical column cannot describe itself two
 * ways. It states no DDL of its own — the schema is Liquibase's.
 */
private fun bookmarkTimestampSqlType(storage: TimestampStorage): String = when (storage) {
    TimestampStorage.ZONED -> currentDialect.dataTypeProvider.timestampWithTimeZoneType()
    TimestampStorage.NAIVE -> currentDialect.dataTypeProvider.timestampType()
}

/**
 * A `created_at` value as a quoted SQL literal, for the paths where Exposed inlines a value instead
 * of binding it.
 *
 * A zoned engine gets an offset-bearing literal at offset 0 — written `+00:00` rather than `Z`,
 * which is the wider-accepted spelling — and a naive engine gets the host zone's wall clock, which
 * is the value [BookmarkTimestampConversion.driverValueFor] would have bound. Six fractional digits
 * on both, matching the microsecond precision the columns declare.
 */
private fun bookmarkTimestampLiteral(value: Instant, storage: TimestampStorage): String =
    when (storage) {
        TimestampStorage.ZONED -> "'" + ZONED_LITERAL_FORMAT.format(
            OffsetDateTime.ofInstant(value, ZoneOffset.UTC),
        ) + "'"

        TimestampStorage.NAIVE -> "'" + NAIVE_LITERAL_FORMAT.format(
            LocalDateTime.ofInstant(value, BookmarkTimestampConversion.hostZone()),
        ) + "'"
    }

/** `2026-08-22 23:55:00.594648+00:00` — a zoned engine's literal form. */
private val ZONED_LITERAL_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSxxx", Locale.ROOT)

/** `2026-08-22 23:55:00.594648` — a naive engine's literal form. */
private val NAIVE_LITERAL_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT)

/**
 * Registers a bookmark table's `created_at` column with the late-resolving mapping of
 * [BookmarkTimestampColumnType].
 *
 * Exists so that the table definitions carry no engine branch of their own: the whole per-engine
 * question lives in this file, and a table declares only that the column is a bookmark timestamp.
 * Applies uniformly to all five bookmark tables — see [TimestampStorage] for why there is one
 * `created_at` rule and not two. `bookmark_ordering` has no such column and must not call this.
 *
 * Registration mirrors the Liquibase-managed schema; it neither creates nor alters anything.
 */
public fun Table.bookmarkCreatedAt(name: String = "created_at"): Column<Instant> =
    registerColumn(name, BookmarkTimestampColumnType.lateResolving())
