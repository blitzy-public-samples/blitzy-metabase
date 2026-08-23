/*
 * metabase.compat.AppDbDataSource
 *
 * The application-database handle a ported Kotlin module is given -- and the whole of how
 * that module reaches Metabase's database.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * A `javax.sql.DataSource` that owns no pool, holds no connection and stores no
 * configuration. Every acquisition asks the host, on the calling thread, for whatever its
 * application database currently is, and then asks THAT object for the connection. The
 * host's own application-database object already implements `javax.sql.DataSource`
 * (`src/metabase/app_db/connection.clj:24-58`), so the productive part of this class is a
 * two-line delegation; everything around it is the diagnostics and the JDBC-contract
 * members that make the delegation safe.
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
 * them, even though reading a dynamic host Var is precisely what it does on every call.
 * That is possible because [ClojureRuntime.deref] returns `Any?` for this exact caller:
 * the value comes back untyped and is cast straight to the JDK interface, so the only
 * host-runtime contact in this file is two string arguments. No host-runtime type is
 * imported, named, or referenced in a string literal here -- the two strings are a
 * namespace name and a Var name, neither of which is a type.
 *
 * The cast is not a leap of faith. The Var's value is declared to be the host's
 * application-database record, and that record declares `javax.sql.DataSource` at
 * `src/metabase/app_db/connection.clj:45`, so the type this file asserts is the type the
 * host guarantees. The cast is still checked rather than forced, because a host whose
 * shape has moved should say so in one clear sentence instead of failing three frames
 * deeper (see [AppDbDataSource.getConnection]).
 *
 * WHAT THIS FILE DELIBERATELY DOES NOT DO
 * -------------------------------------------------------------------------------------
 * No pooling of any kind, no connection wrapper that tracks or reuses a connection, no
 * retry loop, no timeout of its own, no transaction management, no DDL, no schema
 * inspection, and no caching of the resolved delegate "for performance" (AAP 0.2.4 "No
 * schema authority", 0.4.4, 0.7.2, 0.9.4). It does not close the delegate and is not
 * `AutoCloseable`: the pool belongs to the host, which created it and will dispose of it.
 */

package metabase.compat

import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * A [DataSource] over the host's *current* application database, resolved on every single
 * acquisition.
 *
 * Stateless and therefore safe to share across threads: one instance serves every request,
 * and each acquisition reads whatever the calling thread can see at the moment it asks.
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
// Eleven members, and NINE of them are `javax.sql.DataSource`'s own: the two
// `getConnection` arities, `unwrap`, `isWrapperFor`, the log-writer and login-timeout
// accessor pairs, and `getParentLogger`. The count is the JDK interface's, not this class's
// -- the class carries one resolver and one `toString` beyond it -- so splitting the type to
// satisfy a counter would scatter a single JDBC contract across two of them. Suppressed with
// that reason stated, rather than worked around.
@Suppress("TooManyFunctions")
public class AppDbDataSource : DataSource {

    /**
     * Obtains a connection from the host's current application database.
     *
     * Resolves the Var, casts, and delegates -- in that order, on this call, on this
     * thread. The delegate takes the host's read lock, so this call blocks for as long as
     * anything holds the corresponding write lock.
     *
     * @return a live connection from the host's pool; the caller closes it, which returns
     *   it to that pool.
     * @throws SQLException if the host's application database cannot be resolved (see
     *   [resolveApplicationDb]), or -- unwrapped and unaltered -- if the host's own
     *   acquisition fails.
     */
    override fun getConnection(): Connection = resolveApplicationDb().getConnection()

    /**
     * Credentialed arity, present because the delegate implements it
     * (`src/metabase/app_db/connection.clj:53-57`) and a JDBC caller may reasonably use
     * it.
     *
     * Resolution is identical to [getConnection]; the credentials are passed through
     * untouched and are neither inspected nor logged here. Nothing in this design calls
     * this arity -- the host's pool is configured with the credentials the deployment gave
     * it -- but a `DataSource` that answered only one of its two acquisition methods would
     * be a trap of exactly the kind this class exists to avoid.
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
    // The one host contact
    // ---------------------------------------------------------------------------------

    /**
     * Reads the `*application-db*` Var of `metabase.app-db.connection` **now** and returns
     * it as a [DataSource].
     *
     * Called once per acquisition and never memoized, for the two reasons the class
     * documentation gives. [ClojureRuntime.deref] loads the namespace on first use and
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
