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
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAccessor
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
 * The bookmark tables' `created_at` column, mapped to a single canonical instant on every engine.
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
 * ## Canonical representation
 *
 * Every read normalises to [java.time.Instant] regardless of what the driver hands back, which is
 * the "single instant representation" the plan's §0.4.2 requires before serialization and the
 * canonicalization the golden-dataset comparison relies on. [Instant] is the right choice for a
 * further reason: its `toString` renders `2026-08-22T23:55:00.594648Z` — a six-digit fraction and
 * a `Z` — which is exactly the lexical form the retained implementation's responses were observed
 * to carry, so the differential suite's format assertion is satisfied by the canonical type itself
 * rather than by a formatter bolted on later.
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
 * is a stub. It binds an offset-carrying value on a [TimestampStorage.ZONED] engine and a bare
 * wall clock at UTC on a [TimestampStorage.NAIVE] one; the latter is unambiguous only because the
 * session is at UTC, which the backend's own JVM options fix (`deps.edn`'s development alias sets
 * `-Duser.timezone=UTC`, and the Gradle test tasks read those options rather than restating them).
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
    override fun sqlType(): String = when (storage) {
        TimestampStorage.ZONED -> currentDialect.dataTypeProvider.timestampWithTimeZoneType()
        TimestampStorage.NAIVE -> currentDialect.dataTypeProvider.timestampType()
    }

    /**
     * Normalises whatever the driver produced into a [java.time.Instant].
     *
     * Every JDBC shape the three supported drivers are known to return is handled explicitly, in
     * order of specificity:
     *  - [OffsetDateTime] — H2 2.x returns this for `TIMESTAMP WITH TIME ZONE`.
     *  - [ZonedDateTime] — accepted for completeness; carries an instant outright.
     *  - [Instant] — already canonical.
     *  - [Timestamp] — PostgreSQL's and MariaDB Connector/J's `getObject` return type. It already
     *    encodes an absolute instant, so `toInstant` is exact and applies no zone arithmetic of its
     *    own; this is also precisely the value the retained Toucan 2 path sees, which keeps the two
     *    implementations reading the same moment from the same row.
     *  - [LocalDateTime] — a genuinely zoneless reading, interpreted at [NAIVE_ZONE].
     *  - [CharSequence] — some drivers render a timestamp as text; parsed rather than rejected.
     *  - any other [TemporalAccessor] — a generic last resort for a JSR-310 value that carries an
     *    instant.
     *
     * Anything else raises. There is no lenient fallback on purpose: silently coercing an
     * unexpected type is how a wrong timestamp reaches a response body with nothing in the log to
     * explain it.
     *
     * @throws IllegalArgumentException if the value is not a timestamp this mapping understands, or
     *   is text that is not a parseable timestamp. The failure names the runtime type so the driver
     *   responsible is identifiable from the message alone.
     */
    override fun valueFromDB(value: Any): Instant = when (value) {
        is Instant -> value
        is OffsetDateTime -> value.toInstant()
        is ZonedDateTime -> value.toInstant()
        is Timestamp -> value.toInstant()
        is LocalDateTime -> value.toInstant(NAIVE_ZONE)
        is CharSequence -> parseInstant(value.toString())
        is TemporalAccessor -> fromTemporal(value)
        else -> throw IllegalArgumentException(
            "Cannot read a bookmark timestamp from a ${value.javaClass.name}; expected a JDBC " +
                "timestamp or a java.time value carrying an instant.",
        )
    }

    /**
     * Binds an instant in the shape this engine's column expects.
     *
     * [TimestampStorage.ZONED] receives an [OffsetDateTime] at UTC, so the offset travels with the
     * value and the driver performs no zone guesswork. [TimestampStorage.NAIVE] receives a
     * [LocalDateTime] at UTC, matching a column that has nowhere to keep an offset.
     */
    override fun notNullValueToDB(value: Instant): Any = when (storage) {
        TimestampStorage.ZONED -> OffsetDateTime.ofInstant(value, NAIVE_ZONE)
        TimestampStorage.NAIVE -> LocalDateTime.ofInstant(value, NAIVE_ZONE)
    }

    /**
     * Renders an instant as a quoted SQL literal, for the paths where Exposed inlines a value
     * instead of binding it — an unprepared statement, or a logged query.
     *
     * A space separator and a fixed six-digit fraction are used because that form is accepted by
     * all three engines and matches the microsecond precision the columns declare. The offset is
     * written as `+00:00` rather than `Z` on a zoned engine, which is the wider-accepted spelling.
     */
    override fun nonNullValueToString(value: Instant): String {
        val formatter = when (storage) {
            TimestampStorage.ZONED -> ZONED_LITERAL_FORMAT
            TimestampStorage.NAIVE -> NAIVE_LITERAL_FORMAT
        }
        return "'" + formatter.format(OffsetDateTime.ofInstant(value, NAIVE_ZONE)) + "'"
    }

    /**
     * The literal form used where a default value would be rendered. Identical to
     * [nonNullValueToString]: this module never authors a default, and the two forms differing
     * would only invite the conclusion that it does.
     */
    override fun nonNullValueAsDefaultString(value: Instant): String = nonNullValueToString(value)

    /**
     * Parses text produced by a driver that renders timestamps rather than returning objects.
     *
     * Three forms are tried in decreasing specificity, and only [DateTimeParseException] is treated
     * as "try the next form" — every other failure propagates. Whichever form matches, the result
     * is the same canonical [Instant], so the caller cannot tell which one did.
     */
    private fun parseInstant(text: String): Instant {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Cannot read a bookmark timestamp from an empty string." }
        // A rendered timestamp separates date from time with a space where ISO-8601 uses `T`.
        val isoText = trimmed.replaceFirst(' ', 'T')
        return parseOffsetDateTime(isoText)
            ?: parseIsoInstant(isoText)
            ?: parseLocalDateTime(isoText)
            ?: throw IllegalArgumentException(
                "Cannot read a bookmark timestamp from '$text': it is neither an offset timestamp, " +
                    "an instant, nor a zoneless timestamp.",
            )
    }

    /** `2026-08-22T23:55:00.594648+00:00` — an offset-carrying rendering. */
    private fun parseOffsetDateTime(isoText: String): Instant? =
        try {
            OffsetDateTime.parse(isoText).toInstant()
        } catch (ignored: DateTimeParseException) {
            null
        }

    /** `2026-08-22T23:55:00.594648Z` — the canonical instant rendering. */
    private fun parseIsoInstant(isoText: String): Instant? =
        try {
            Instant.parse(isoText)
        } catch (ignored: DateTimeParseException) {
            null
        }

    /** `2026-08-22T23:55:00.594648` — a zoneless rendering, interpreted at [NAIVE_ZONE]. */
    private fun parseLocalDateTime(isoText: String): Instant? =
        try {
            LocalDateTime.parse(isoText).toInstant(NAIVE_ZONE)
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

    /**
     * The two factories and the single zone constant.
     *
     * The constructor is private so that a caller has to choose, explicitly, between a mapping
     * pinned to one engine and one that resolves per call — the distinction that decides whether
     * the type is usable in a class-initialised table definition.
     */
    public companion object {

        /**
         * The zone a zoneless value is interpreted in, and the zone every bound value is expressed
         * in: UTC, always.
         *
         * A naive `timestamp(6)` has no offset of its own, so *some* zone has to be chosen, and UTC
         * is the only choice that is both deterministic and independent of the host's
         * configuration. It also matches the JVM the backend runs under, whose timezone the
         * repository's own development alias fixes at UTC.
         */
        public val NAIVE_ZONE: ZoneOffset = ZoneOffset.UTC

        /** `2026-08-22 23:55:00.594648+00:00` — a zoned engine's literal form. */
        private val ZONED_LITERAL_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSxxx", Locale.ROOT)

        /** `2026-08-22 23:55:00.594648` — a naive engine's literal form. */
        private val NAIVE_LITERAL_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT)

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
