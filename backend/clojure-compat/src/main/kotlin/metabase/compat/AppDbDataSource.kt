/*
 * metabase.compat.AppDbDataSource
 *
 * The application-database handle a ported Kotlin module is given -- and the whole of how
 * that module reaches Metabase's database.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * A `javax.sql.DataSource` that owns no pool, holds no connection and stores no
 * configuration. Every acquisition asks the host, on the calling thread, two questions in
 * this order:
 *
 *   1. does the caller already hold a connection that host code is executing on? If it
 *      does, the module JOINS it rather than opening a second one -- see the ambient-
 *      connection section on the class below, which is where the reasoning lives;
 *   2. otherwise, what is the host's application database right now? Whatever it is, that
 *      object is asked for the connection.
 *
 * The host's own application-database object already implements `javax.sql.DataSource`
 * (`src/metabase/app_db/connection.clj:24-58`), so the productive part of this class is a
 * two-line delegation; everything around it is the diagnostics, the borrowed-connection
 * wrapper and the JDBC-contract members that make the delegation safe.
 *
 * `RingEntryPoint` constructs one instance and puts it in the `HostServices` record handed
 * to a module at `init`; the module's own configuration passes it to Exposed's
 * `Database.connect(...)`. That is the entire wiring. There is no second connection pool,
 * no transaction manager and no property this class reads -- which is what lets AAP 0.9.4
 * record "it adds no new database pool" as a fact of the design rather than an aspiration
 * (AAP 0.4.4 "Connection acquisition", 0.7.2).
 *
 * WHERE THIS SITS RELATIVE TO THE SEAM (AAP 0.2.4, 0.4.1)
 * -------------------------------------------------------------------------------------
 * Exactly five sources in this package may NAME a host-runtime type -- ClojureRuntime,
 * RingTypes, BoundaryFacadeImpl, RingEntryPoint and ScopeGuard -- and this is NOT one of
 * them, even though reading two dynamic host Vars is precisely what it does on every call.
 * That is possible because [ClojureRuntime.deref] returns `Any?` for this exact caller:
 * each value comes back untyped and is cast straight to a JDK interface, so the only
 * host-runtime contact in this file is four string arguments. No host-runtime type is
 * imported, named, or referenced in a string literal here -- the four strings are two
 * namespace names and two Var names, none of which is a type.
 *
 * Neither cast is a leap of faith. `*application-db*` is declared to hold the host's
 * application-database record, and that record declares `javax.sql.DataSource` at
 * `src/metabase/app_db/connection.clj:45`; `*current-connectable*` is documented by
 * toucan2 as holding "the current connectable", which is a `java.sql.Connection` for the
 * one case this file acts on and something else entirely for every other, so that cast is
 * a *test* rather than an assertion. Both are checked rather than forced, because a host
 * whose shape has moved should say so in one clear sentence instead of failing three
 * frames deeper (see [AppDbDataSource.getConnection]).
 *
 * WHAT THIS FILE DELIBERATELY DOES NOT DO
 * -------------------------------------------------------------------------------------
 * No pooling of any kind, no connection that is tracked, cached or reused between
 * acquisitions, no retry loop, no timeout of its own, no transaction management of its
 * own, no DDL, no schema inspection, and no caching of the resolved delegate "for
 * performance" (AAP 0.2.4 "No schema authority", 0.4.4, 0.7.2, 0.9.4). It does not close
 * the delegate and is not `AutoCloseable`: the pool belongs to the host, which created it
 * and will dispose of it.
 *
 * The borrowed-connection wrapper below is not an exception to any of that. It holds
 * nothing across calls, is created fresh per acquisition, and exists to *decline* the seven
 * lifecycle calls that would disturb a transaction the host owns -- which is the opposite of
 * managing one.
 */

package metabase.compat

import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * A [DataSource] that joins the connection the host is already working on when there is
 * one, and otherwise draws from the host's *current* application database, resolved on
 * every single acquisition.
 *
 * Stateless and therefore safe to share across threads: one instance serves every request,
 * and each acquisition reads whatever the calling thread can see at the moment it asks.
 *
 * ### The host's ambient connection comes first -- and that is fidelity, not accommodation
 *
 * Before the application database is resolved at all, every acquisition reads the Var
 * `*current-connectable*` of the namespace `toucan2.connection`. When it holds a
 * `java.sql.Connection`, **that** connection is what the module gets -- wrapped, for the
 * reasons in the next section. When it holds anything else, or nothing, the acquisition
 * proceeds to the application database exactly as it did before this branch existed.
 *
 * This mirrors the retained implementation rather than accommodating a test. That Var is
 * how the host's data-access layer resolves the connection for any statement issued
 * without an explicit one: toucan2 declares it as the current connectable or connection,
 * used by any Toucan method called without an explicit connectable in preference to the
 * `:default` one (`toucan2/connection.clj:64-68` in toucan2 1.0.572), and binds it
 * around the body of every `with-connection` and `with-transaction`
 * (`bind-current-connectable-fn`, `:133-143`, installed by the `:around` methods at `:146`
 * and `:285`). So every statement the retained `bookmarks` namespaces issue inside such a
 * scope runs on that connection, and one issued outside it opens its own. A port that
 * always opened its own would not be a port of the same behaviour -- it would be a
 * different program that happens to agree whenever no scope is open.
 *
 * *On a production request the branch does not fire and the acquisition is unchanged.*
 * Nothing in the Ring stack, the `+auth` wrapper or the session middleware binds that Var,
 * so on a real `/api/bookmark` request it holds its `nil` root (`:64-68`) and this class
 * behaves byte-for-byte as it did before. Where it *is* bound is where fidelity is
 * measured: `test/metabase/test/redefs.clj:26-28` wraps every top-level `mt/with-temp` in
 * `(t2.connection/with-transaction [_ *current-connectable* {:rollback-only true}])`, so
 * the fixture rows the retained implementation reads are UNCOMMITTED rows on that one
 * connection. A module holding a second connection from the pool cannot see them, and the
 * symptom is not a subtle ordering difference: it is a foreign-key violation on insert (a
 * bookmark row referencing a collection only the open transaction can see) and an empty
 * list where the retained leg answers rows. `mt/user-http-request` reaches the handler
 * through `@(future ...)` (`test/metabase/test/http_client.clj:480`), and Clojure's
 * `future` conveys the caller's dynamic bindings to the thread it runs on, so the binding
 * is readable exactly where this class needs it.
 *
 * *A connection the host has marked unshared is correctly not joined, and not by a special
 * case here.* toucan2's `unshared-connection!` binds `nil` in place of such a connection
 * precisely so that ambient work does not join it -- in its own words, ambient calls in
 * its body "run (and commit) on their own connections" (`:76-90`). This class reads that
 * `nil` as "no ambient connection" and goes to the pool, which is the same thing the
 * retained implementation does under the same mark.
 *
 * ### Why the ambient connection is wrapped rather than handed over
 *
 * The module would be borrowing a connection whose transaction belongs to someone else,
 * and the borrower's ordinary lifecycle calls would damage it. Exposed treats the
 * connection it is given as its own: `JdbcConnectionImpl` (Exposed 1.3.0,
 * `org.jetbrains.exposed.v1.jdbc.statements.jdbc`) invokes `Connection.setAutoCommit`,
 * `commit`, `rollback`, `rollback(Savepoint)`, `setTransactionIsolation` and `close`
 * directly, and its transaction implementation calls the commit, rollback, autocommit and
 * close of that wrapper around every `transaction { }` block. On a *borrowed* connection
 * each of those is a defect rather than housekeeping:
 *
 * - `close()` would return the owner's connection to the pool while the owner is still
 *   using it, and every subsequent statement of the owner's would fail;
 * - `commit()` would commit work the owner has not finished -- and in the rollback-only
 *   fixture case would persist rows the owner has promised to discard, leaking test data
 *   into the next test;
 * - `rollback()` would silently discard the owner's own uncommitted rows, which is the
 *   most damaging of the seven because nothing reports it;
 * - `rollback(Savepoint)` is the same act aimed at a marker, and nothing in this design
 *   creates a savepoint to aim it at;
 * - `setAutoCommit(true)` commits as a side effect and ends the transaction outright
 *   (JDBC's `Connection.setAutoCommit` contract);
 * - `setTransactionIsolation(...)` is not the borrower's decision and is rejected outright
 *   mid-transaction by several engines;
 * - `abort(Executor)` is `close()` without the courtesy: it terminates the connection and
 *   discards the transaction. Nothing in this design calls it, and it is declined for the
 *   same reason `close()` is rather than left delegating on the strength of that -- a member
 *   whose only possible effect is to destroy something the borrower does not own.
 *
 * All seven are therefore inert on the wrapper and **everything else delegates** --
 * statements, metadata, warnings, savepoint creation and release, `isClosed()`, the session
 * settings a borrower may legitimately change, the whole remainder of the interface. This is
 * the shape any transaction-aware connection proxy has, Spring's
 * `TransactionAwareDataSourceProxy` being the familiar example; it is written out here from
 * first principles because this module has no Spring on its classpath and must not acquire
 * one. The guarantee is about the calls a borrower makes on a connection it believes it owns
 * -- it is not a security boundary, and `unwrap` delegates like every other member.
 *
 * ### Why the dynamic Var, and not the host's `data-source` accessor
 *
 * The host exposes two ways to reach the database and they are not interchangeable.
 *
 * The Var `*application-db*`, in the namespace `metabase.app-db.connection`, holds a
 * record that implements `javax.sql.DataSource` itself, and both of its `getConnection`
 * arities take a reentrant **read** lock around the acquisition and release it in a
 * `finally` (`src/metabase/app_db/connection.clj:46-51` and `:53-57`). That lock is
 * documented in the record's own field comment (`:33-43`) as existing so
 * `metabase.testing-api.api` can hold the **write** lock while it restores the
 * application database from a SQL dump,
 * during which -- in the host's words -- it is important that we do not allow anyone to
 * access the DB. Holding the write lock does not disturb connections already open; it
 * prevents *new* ones from being acquired.
 *
 * The accessor `data-source` returns `(.data-source *application-db*)`
 * (`src/metabase/app_db/connection.clj:112-116`, re-exported from
 * `metabase.app-db.core` at `src/metabase/app_db/core.clj:34-38`) -- the raw pooled data
 * source from *inside* that record, with the lock left behind. It is the ambient idiom in
 * the retained code and it is the wrong target here: a module acquiring connections
 * through it would keep handing them out in the middle of a restore, which is precisely
 * the condition the lock exists to prevent. Going through the Var inherits the gate for
 * free, and AAP 0.10.3 asserts it directly -- a test takes the write lock and requires
 * that this class's acquisition **blocks** rather than proceeding.
 *
 * ### Why resolution has to be late
 *
 * Two separate reasons, and either alone would be sufficient.
 *
 * *Correctness across databases.* `*application-db*` is a dynamic Var and the host rebinds
 * it. The `:test` alias in `deps.edn` runs against an in-memory H2 created *after* boot
 * (`-Dmb.db.in.memory=true`), and the application-database matrix switches engine per job
 * through `-Dmb.db.type` / `-Dmb.db.connection.uri`. A `DataSource` captured once at
 * module-initialization time would freeze whichever binding happened to be in effect then,
 * and would then serve the wrong database for the rest of the process. Resolving per
 * acquisition is what makes one module context correct across H2, PostgreSQL and MySQL --
 * the property the golden-dataset comparison of AAP 0.7.1 exercises on all three, and
 * which AAP 0.10.3 pins down with a test that rebinds the Var under a live module context
 * and requires the next query to land on the new database.
 *
 * *Nothing may be resolved early enough to open a pool.* The host constructs
 * `*application-db*` with `:create-pool? true` (`src/metabase/app_db/connection.clj:91-94`),
 * so merely loading that namespace opens a connection pool. This package is touched far
 * earlier than the first request: `src/metabase/api_routes/routes.clj:172` is an
 * unconditional top-level `def` whose `"/bookmark"` entry at `:182` names
 * `RingEntryPoint` on both arms of the `-Dmb.bookmarks.impl=clojure` rollback switch, so
 * the class is referenced during the release ahead-of-time compilation sweep and by every
 * tool that loads the route map. Requiring the host namespace from a constructor or a
 * class initializer here would therefore open a database pool during a build step that has
 * no database. Hence: this class's construction does nothing at all, and the first host
 * contact happens inside a `getConnection` call.
 *
 * Both properties are the same single rule -- no field of this class holds a resolved
 * [DataSource] or a [Connection] -- which is why there is no such field to find.
 *
 * ### Inherited members are answered locally, never delegated
 *
 * `DataSource` extends `javax.sql.CommonDataSource` and `java.sql.Wrapper`, so the
 * interface is wider than its two `getConnection` methods -- and the host record
 * implements *only* those two (`src/metabase/app_db/connection.clj:45-58`). The remaining
 * members are consequently abstract on the object this class delegates to, so forwarding
 * one would raise `AbstractMethodError`. Every one of them is therefore answered from this
 * class alone, under a single policy: **answer truthfully, touch nothing.** The getters
 * return the values JDBC defines for "nothing is configured" (`null` log writer, login
 * timeout `0`), the setters accept and ignore, and the one member whose signature admits
 * no such value -- [getParentLogger], which must return a non-null logger -- throws
 * [SQLFeatureNotSupportedException], the conventional answer for a wrapper that owns no
 * logging.
 *
 * That these members exist at all is the point: Exposed's `Database.connect(dataSource)`
 * calls `getConnection()` and nothing else, so a mistake here would not surface on the hot
 * path. It would surface late, from some unrelated tool that probes a `DataSource` -- and a
 * probe is exactly the caller least able to interpret an `AbstractMethodError` from three
 * layers down.
 */
// Twelve members, and NINE of them are `javax.sql.DataSource`'s own: the two
// `getConnection` arities, `unwrap`, `isWrapperFor`, the log-writer and login-timeout
// accessor pairs, and `getParentLogger`. The count is the JDK interface's, not this class's
// -- the class carries two Var resolvers and one `toString` beyond it -- so splitting the
// type to satisfy a counter would scatter a single JDBC contract across two of them.
// Suppressed with that reason stated, rather than worked around.
@Suppress("TooManyFunctions")
public class AppDbDataSource : DataSource {

    /**
     * Obtains a connection: the host's ambient one if the calling thread has one, otherwise
     * a fresh one from the host's current application database.
     *
     * Both branches resolve on this call, on this thread, and nothing is remembered between
     * calls. The ambient branch reads `*current-connectable*` and, on a hit, returns a
     * wrapper that cannot end the host's transaction -- see [ParticipatingConnection] and
     * the class documentation for why joining is the faithful behaviour. The fallback
     * branch resolves the Var, casts, and delegates; that delegate takes the host's read
     * lock, so the call blocks for as long as anything holds the corresponding write lock.
     *
     * @return a live connection. On the fallback branch it is the caller's to close, which
     *   returns it to the host's pool; on the ambient branch closing it is a no-op, because
     *   the connection belongs to the host code that opened it.
     * @throws SQLException if the ambient Var cannot be read (see [ambientConnection]), if
     *   the host's application database cannot be resolved (see [resolveApplicationDb]),
     *   or -- unwrapped and unaltered -- if the host's own acquisition fails.
     */
    override fun getConnection(): Connection =
        ambientConnection()?.let(::ParticipatingConnection)
            ?: resolveApplicationDb().getConnection()

    /**
     * Credentialed arity, present because the delegate implements it
     * (`src/metabase/app_db/connection.clj:53-57`) and a JDBC caller may reasonably use
     * it.
     *
     * Resolution is the application-database branch of [getConnection]; the credentials are
     * passed through untouched and are neither inspected nor logged here. Nothing in this
     * design calls this arity -- the host's pool is configured with the credentials the
     * deployment gave it -- but a `DataSource` that answered only one of its two acquisition
     * methods would be a trap of exactly the kind this class exists to avoid.
     *
     * **The ambient-connection branch deliberately does not apply here.** A caller that
     * names a user and a password is asking to be authenticated as that user; handing back
     * a connection opened by somebody else, under whatever credentials *they* used, would
     * ignore both arguments while appearing to honour them. Silently ignoring credentials
     * is the worse failure of the two, so this arity always goes to the host's application
     * database.
     *
     * @param username database user, forwarded verbatim; `null` is permitted and is the
     *   delegate's business to interpret.
     * @param password database password, forwarded verbatim and never retained.
     * @return a live connection from the host's pool.
     * @throws SQLException as for [getConnection].
     */
    override fun getConnection(username: String?, password: String?): Connection =
        resolveApplicationDb().getConnection(username, password)

    // ---------------------------------------------------------------------------------
    // The two host contacts
    // ---------------------------------------------------------------------------------

    /**
     * Reads the `*current-connectable*` Var of `toucan2.connection` **now** and returns its
     * value only if it is a [Connection].
     *
     * The type test is the whole logic. That Var legitimately holds many things that are
     * *not* a connection -- a keyword naming a connectable, a `DataSource`, a JDBC spec map,
     * `nil` -- and none of them is a connection this module could join: they are recipes for
     * obtaining one, so acting on them would mean opening a connection, which is what the
     * fallback branch already does properly and with the host's read lock. Only an actual
     * open `java.sql.Connection` means "host code is working on this connection right now".
     *
     * Called once per acquisition and never memoized: a connection is ambient for the
     * duration of one host scope, so a remembered one would be a closed one.
     *
     * **Liveness is deliberately not tested, and that is the faithful choice.** A bound
     * connection is joined whatever state it is in; there is no `isClosed` pre-check and no
     * fallback for a closed one. If the host has left a closed connection bound, a statement
     * on it fails -- which is precisely what happens to the retained implementation in the
     * same situation, since toucan2 issues its statements on whatever that Var holds. Quietly
     * substituting a fresh connection instead would turn that loud failure into work silently
     * committed OUTSIDE the transaction the caller believes it is inside, which is the exact
     * defect this branch exists to remove. The failure is also the host's to fix rather than
     * this class's to paper over: nothing in this module binds that Var.
     *
     * A failure to *read* the Var is reported rather than swallowed, and that choice is
     * deliberate: falling back to a fresh connection on a read failure would mean silently
     * running work outside a transaction the caller believes it is inside, which is the
     * exact defect this branch exists to remove -- and it would do so invisibly, on some
     * future host whose namespace layout has moved. Any classpath that can serve this
     * module a connection at all can load this namespace, because the host's own data
     * access is built on it.
     *
     * @return the ambient connection, or `null` when there is none to join -- which is the
     *   case on every production request.
     * @throws SQLException if the Var cannot be read at all.
     */
    private fun ambientConnection(): Connection? {
        val current: Any? = try {
            ClojureRuntime.deref(CURRENT_CONNECTABLE_NAMESPACE, CURRENT_CONNECTABLE_VAR)
        } catch (@Suppress("TooGenericExceptionCaught") failure: RuntimeException) {
            // Deliberately broad for the same reason as in `resolveApplicationDb` below: a
            // namespace that will not load and an unbound var arrive as different unchecked
            // exceptions and mean one thing here -- this class cannot tell whether it is
            // inside a host transaction. `Error` is deliberately NOT caught.
            throw SQLException(
                "Could not read $QUALIFIED_CURRENT_CONNECTABLE_VAR from the host application, so this module " +
                    "cannot tell whether the caller already holds a connection whose transaction its " +
                    "statements must join. Acquiring a second connection instead would run this work outside " +
                    "that transaction and report nothing, so the acquisition fails here instead. The host's " +
                    "own data access is built on this namespace; a classpath that cannot load it cannot " +
                    "serve a connection either.",
                CONNECTION_EXCEPTION_SQL_STATE,
                failure,
            )
        }
        return current as? Connection
    }

    /**
     * Reads the `*application-db*` Var of `metabase.app-db.connection` **now** and returns
     * it as a [DataSource].
     *
     * Called once per acquisition that reaches it -- an acquisition that joins the host's
     * ambient connection never gets here -- and never memoized, for the two reasons the
     * class documentation gives. [ClojureRuntime.deref] loads the namespace on first use and
     * caches the Var *handle* but never its value, so this is a thread-local read of the
     * binding visible to the calling thread -- which is what makes a rebound application
     * database take effect immediately.
     *
     * Failures are translated rather than propagated raw. A resolution failure is reported
     * as a [SQLException] with SQL state class `08` (connection exception) because that is
     * what the caller is entitled to expect from `getConnection`, and because Exposed
     * reports an absent or unusable data source very obscurely otherwise. The cause is
     * always attached. Note the boundary carefully: only the *resolution* is wrapped. The
     * delegate's own `getConnection` is invoked outside this function, so a failure inside
     * the host's pool -- or the blocking behaviour of its read lock -- reaches the caller
     * exactly as the host produced it.
     */
    private fun resolveApplicationDb(): DataSource {
        val current: Any? = try {
            ClojureRuntime.deref(APPLICATION_DB_NAMESPACE, APPLICATION_DB_VAR)
        } catch (@Suppress("TooGenericExceptionCaught") failure: RuntimeException) {
            // Deliberately broad, and narrower than it looks: `deref` reports a namespace
            // that will not load and a var that is unbound as unchecked exceptions, and
            // both mean the same thing to a caller asking for a connection -- there is no
            // application database to be had. `Error` is deliberately NOT caught: a
            // linkage or resource failure is not a resolution problem and must propagate
            // untouched.
            throw SQLException(
                "Could not read $QUALIFIED_APPLICATION_DB_VAR from the host application. This module runs " +
                    "inside the retained Metabase JVM and does not supply an application database of its " +
                    "own, so there is no fallback: the host namespace must be loadable and the var bound.",
                CONNECTION_EXCEPTION_SQL_STATE,
                failure,
            )
        }
        return current as? DataSource
            ?: throw SQLException(unusableApplicationDbMessage(current), CONNECTION_EXCEPTION_SQL_STATE)
    }

    // ---------------------------------------------------------------------------------
    // The borrowed connection
    // ---------------------------------------------------------------------------------

    /**
     * A [Connection] that does everything the host's ambient connection does, except end
     * its transaction or hand it back to the pool.
     *
     * Handed out by [getConnection] when, and only when, the calling thread already has a
     * connection bound (see [ambientConnection]). Statements, metadata, warnings and
     * savepoint creation all reach [owner] untouched by Kotlin's interface delegation; the
     * seven members below are the complete set that is inert, and the class documentation
     * gives the specific damage each of them would otherwise do.
     *
     * *Not a lifecycle owner.* This wrapper is created per acquisition, holds no state of
     * its own, and is discarded when the borrower drops it. It never closes [owner], never
     * marks it, and never counts anything: the host code that opened the connection closes
     * it, on its own schedule, and nothing here can bring that forward or hold it up.
     *
     * @property owner the host's connection. Borrowed, never adopted.
     */
    private class ParticipatingConnection(private val owner: Connection) : Connection by owner {

        /**
         * Inert. The borrower is done with the connection; the owner is not.
         *
         * Exposed closes the connection at the end of every `transaction { }` block, and on
         * a borrowed connection that would return the host's connection to the pool
         * underneath it -- so the *next* statement the host issues, not this module's, is
         * what would fail. Nothing is leaked by declining: the connection this instance
         * wraps was already open before this module was asked for one, and its owner will
         * close it.
         */
        override fun close() {
            // Intentionally empty; see the KDoc above. A documented refusal, not an
            // unimplemented member.
        }

        /**
         * Inert. Committing is the owner's decision and its timing is the owner's contract.
         *
         * On a rollback-only scope this is the difference between a fixture that disappears
         * and one that persists into the next test.
         */
        override fun commit() {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Inert, and the most important of the seven: a real rollback here would discard the
         * owner's own uncommitted work, and JDBC gives it no way to notice.
         */
        override fun rollback() {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Inert, for the reason [rollback] is: it discards work on a transaction this
         * connection does not own. Savepoint *creation* still delegates, so a borrower that
         * takes a savepoint gets a real one; nothing in this design takes one.
         *
         * @param savepoint ignored.
         */
        override fun rollback(savepoint: java.sql.Savepoint?) {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Inert. Enabling auto-commit commits the transaction in progress as a side effect
         * (JDBC's `Connection.setAutoCommit` contract), so honouring this call would end the
         * owner's transaction and commit whatever it had done so far. The getter still
         * delegates, so a borrower that asks reads the owner's real setting.
         *
         * @param autoCommit ignored.
         */
        override fun setAutoCommit(autoCommit: Boolean) {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Inert. The isolation level of a transaction already in progress is not the
         * borrower's to change, and several engines reject the attempt outright. The getter
         * still delegates.
         *
         * @param level ignored.
         */
        override fun setTransactionIsolation(level: Int) {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Inert. `abort` terminates the connection and discards its transaction, so on a
         * borrowed connection it is [close] with the damage brought forward -- and unlike
         * `close` it cannot be undone by anything the owner does. Nothing in this design
         * calls it; it is declined rather than left delegating because a member whose only
         * possible effect is to destroy the owner's connection has no correct behaviour for a
         * borrower.
         *
         * @param executor ignored; no work is scheduled on it, so nothing is left running.
         */
        override fun abort(executor: java.util.concurrent.Executor?) {
            // Intentionally empty; see the KDoc above.
        }

        /**
         * Names the owner's class, never the owner.
         *
         * A connection's own `toString` can carry a JDBC URL, and a JDBC URL can carry
         * credentials -- which is why the host's data-access layer logs "the connection
         * class or pretty representation rather than the connection type itself to avoid
         * leaking sensitive creds" (`toucan2/connection.clj:151-152`). A diagnostic print of
         * a borrowed connection follows the same rule.
         */
        override fun toString(): String = "ParticipatingConnection(borrowed ${owner.javaClass.name})"
    }

    // ---------------------------------------------------------------------------------
    // Inherited members -- every one answered locally, none delegated
    // ---------------------------------------------------------------------------------
    //
    // NOT A SIMPLIFICATION OPPORTUNITY. The object resolved above implements exactly two
    // methods of `javax.sql.DataSource` -- the two `getConnection` arities
    // (`src/metabase/app_db/connection.clj:45-58`) -- so every member below is abstract on
    // it, and forwarding any one of them would raise `AbstractMethodError` at the first
    // call. Anyone tempted to "tidy" this block into a delegation should re-read that
    // range of the host source first.
    //
    // The two `default` factory methods the interfaces supply -- `createConnectionBuilder`
    // on `DataSource` and `createShardingKeyBuilder` on `CommonDataSource` -- are left to
    // their inherited implementations, which throw `SQLFeatureNotSupportedException`. That
    // is already the right answer for this class and needs no override; because they are
    // `default` rather than abstract, the delegate's silence about them is harmless.

    /**
     * Answers against **this** wrapper, never the delegate.
     *
     * The delegate is the host's application-database record and is not something a module
     * may hold: handing it out through `unwrap` would put a host-runtime value in the
     * caller's hands, which is the one thing the seam rule forbids (AAP 0.2.4). A caller
     * that genuinely needs the host object can ask the host.
     *
     * @param iface the interface to unwrap to; must not be `null`, per the JDBC contract.
     * @return this instance, when it implements [iface].
     * @throws SQLException when it does not.
     */
    override fun <T> unwrap(iface: Class<T>): T =
        if (iface.isInstance(this)) {
            iface.cast(this)
        } else {
            throw SQLException(
                "${javaClass.name} does not implement ${iface.name}. It wraps the host's application " +
                    "database, which it deliberately does not expose.",
            )
        }

    /**
     * The predicate form of [unwrap], answered against this wrapper for the same reason.
     *
     * @param iface the interface to test; must not be `null`, per the JDBC contract.
     * @return `true` when this instance implements [iface].
     */
    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

    /**
     * @return `null`, JDBC's value for "no log writer is set". This class writes no log of
     *   its own -- it has no logging dependency to write one with -- and the host logs its
     *   own pool activity through its own logging stack.
     */
    override fun getLogWriter(): PrintWriter? = null

    /**
     * Accepted and ignored.
     *
     * Ignoring is the truthful answer here rather than a shortcut: this class holds no
     * configuration to store the writer in, and applying it to the host's pool would be a
     * module reconfiguring the host -- out of scope by the AAP's own MUST-NOTs. Throwing
     * instead would be worse: these members are reached by tools that merely *probe* a
     * `DataSource`, and failing a probe is the late, obscure breakage this whole block
     * exists to prevent.
     *
     * @param out ignored.
     */
    override fun setLogWriter(out: PrintWriter?) {
        // Intentionally empty; see the KDoc above. This is a documented no-op, not an
        // unimplemented member.
    }

    /**
     * @return `0`, JDBC's value for "the default system login timeout applies". Login
     *   timeouts belong to the host's pool configuration, which this class does not read.
     */
    override fun getLoginTimeout(): Int = 0

    /**
     * Accepted and ignored, for the reasons given on [setLogWriter].
     *
     * @param seconds ignored.
     */
    override fun setLoginTimeout(seconds: Int) {
        // Intentionally empty; see the KDoc above. This is a documented no-op, not an
        // unimplemented member.
    }

    /**
     * Unsupported: this class owns no logger, and the signature admits no neutral value --
     * the JDBC contract requires a non-null [Logger] -- so the conventional
     * [SQLFeatureNotSupportedException] is the only truthful answer available.
     *
     * @throws SQLFeatureNotSupportedException always.
     */
    override fun getParentLogger(): Logger =
        throw SQLFeatureNotSupportedException(
            "${javaClass.name} owns no logger: it delegates to the host's application database, which logs " +
                "through the host's own logging stack.",
        )

    /**
     * Names the Var this instance reads, without reading it.
     *
     * Deliberately resolution-free. A diagnostic print -- from a debugger, a logging
     * framework rendering an object, or a test failure message -- must never be the thing
     * that loads a host namespace and opens a connection pool, for the reason recorded in
     * the class documentation.
     */
    override fun toString(): String = "AppDbDataSource($QUALIFIED_APPLICATION_DB_VAR)"

    /**
     * Constants and the one pure helper.
     *
     * The helper lives here rather than on the class for two reasons that happen to agree:
     * it reads no instance state, and the class's own member list is then exactly the JDBC
     * interface plus the resolver -- which is the list a reviewer checking this class
     * against `javax.sql.DataSource` wants to read.
     */
    private companion object {

        /** Host namespace holding the application-database Var. Not a type name. */
        private const val APPLICATION_DB_NAMESPACE: String = "metabase.app-db.connection"

        /**
         * The dynamic Var's name, earmuffs included, exactly as the host declares it at
         * `src/metabase/app_db/connection.clj:91`.
         */
        private const val APPLICATION_DB_VAR: String = "*application-db*"

        /** Qualified rendering, used in every diagnostic so the failure names its source. */
        private const val QUALIFIED_APPLICATION_DB_VAR: String =
            "$APPLICATION_DB_NAMESPACE/$APPLICATION_DB_VAR"

        /**
         * Host namespace holding the ambient-connection Var. Not a type name.
         *
         * Already loaded by the time this class can be called: it is named in
         * `RingEntryPoint.BOUNDARY_NAMESPACES`, which the mount warms, and `toucan2.core`
         * requires it directly anyway (`toucan2/core.clj`). So the `require` inside
         * [ClojureRuntime.deref] is a memoized no-op here rather than a first load. Unlike
         * `metabase.app-db.connection`, loading it opens nothing.
         */
        private const val CURRENT_CONNECTABLE_NAMESPACE: String = "toucan2.connection"

        /**
         * The dynamic Var's name, earmuffs included, exactly as toucan2 declares it at
         * `toucan2/connection.clj:64` in 1.0.572.
         */
        private const val CURRENT_CONNECTABLE_VAR: String = "*current-connectable*"

        /** Qualified rendering, for the same reason as [QUALIFIED_APPLICATION_DB_VAR]. */
        private const val QUALIFIED_CURRENT_CONNECTABLE_VAR: String =
            "$CURRENT_CONNECTABLE_NAMESPACE/$CURRENT_CONNECTABLE_VAR"

        /**
         * SQL state `08001`, "unable to establish connection", from the SQL standard's
         * class `08` (connection exception).
         *
         * Set on every acquisition failure this class raises itself, so a caller that
         * categorizes by SQL state class -- rather than by message text -- classifies
         * "there is no application database to acquire from" correctly. Failures raised by
         * the host's pool carry the host's own state and are never rewritten, and the
         * non-acquisition failures ([unwrap], [getParentLogger]) carry none, because the
         * SQL standard defines no state for them and inventing one would mislead.
         */
        private const val CONNECTION_EXCEPTION_SQL_STATE: String = "08001"

        /**
         * Explains why a resolved value cannot serve as a [DataSource].
         *
         * Split out so [resolveApplicationDb] keeps a single exit for the failure case
         * while the two genuinely different diagnoses -- nothing there at all, versus
         * something there of the wrong shape -- stay distinguishable to whoever reads the
         * log. Both name the var, because a message that does not is a message that sends
         * its reader looking in the wrong module.
         */
        private fun unusableApplicationDbMessage(current: Any?): String =
            if (current == null) {
                "$QUALIFIED_APPLICATION_DB_VAR resolved to nothing. The var is there but holds no value on " +
                    "this thread, which means the host's application database has not been set up yet -- a " +
                    "module must not be asked for a connection before the host has one."
            } else {
                "$QUALIFIED_APPLICATION_DB_VAR holds a ${current.javaClass.name}, which does not implement " +
                    "javax.sql.DataSource. This module is compiled against a host whose application database " +
                    "is itself a DataSource; that contract has changed and this class must be updated with it."
            }
    }
}
