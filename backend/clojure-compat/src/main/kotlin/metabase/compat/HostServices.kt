/*
 * metabase.compat.HostServices
 *
 * The complete set of host capabilities a ported Kotlin module receives -- and, because the
 * set is complete, the reason a ported module needs nothing else from the host.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * Two values in a box: the interop facade, and the application-database `DataSource`. The
 * host builds one instance, hands it to a module once, and that is the whole of the
 * module's access to the application it lives inside. Identity, authorization and content
 * validation arrive through the first member; database connections through the second;
 * nothing else arrives at all.
 *
 * That it is a small, CLOSED value rather than an open registry is the entire point. A
 * registry ("give me the host service named X") would make the interop boundary a matter
 * of what a module asks for at runtime; a two-member record makes it a matter of what the
 * host is willing to compile into a public type. The second is checkable, and it is what
 * the pilot's boundary gates measure (AAP 0.2.4, 0.9.1.1, 0.9.2).
 *
 * TWO CONSTRAINTS THAT ARE CONTRACTUAL RATHER THAN STYLISTIC
 * -------------------------------------------------------------------------------------
 *   1. THE SIGNATURE BELOW IS FROZEN. This is one of the EIGHT SPI types of
 *      `metabase.compat` -- ModuleHandler, HostServices, HostRequest, HostResponse,
 *      BoundaryFacade, TargetKind, AccessResult and ContentCheck (AAP 0.2.4, 0.4.5).
 *      `backend/build.gradle.kts` reads the constant pool of every class the ported module
 *      compiles and fails THAT module's build on any `metabase.compat` reference outside
 *      those eight names, and the ported module destructures this type into its Spring
 *      beans. So a rename, a reorder, a retype or an ADDED member is not a local edit: it
 *      breaks a different module's build, with an error that points at the wrong file. It
 *      also perturbs the content-derived publication version the root build computes by
 *      hashing this tree's sources -- a string written literally into `deps.edn` and
 *      re-checked in CI -- so even a cosmetic rewrite has a cost outside this directory
 *      (AAP 0.6.3).
 *   2. THIS FILE NAMES NO HOST-RUNTIME TYPE. Exactly five sources in this package may hold
 *      them -- ClojureRuntime, RingTypes, BoundaryFacadeImpl, RingEntryPoint and ScopeGuard
 *      (AAP 0.4.1) -- and this is not one of them. Hence zero imports: [BoundaryFacade] is
 *      same-package and `javax.sql.DataSource` is written out in full, exactly as the AAP
 *      prints the declaration. No Spring, servlet, persistence or JSON type appears either;
 *      none is on this module's compile classpath, so none could compile here even if it
 *      were wanted.
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly
 * that -- so no rule governs this file, and its absence is not licence to lower the bar.
 * What binds instead is the AAP: 0.9.2's verbatim Interop Boundary clause and its MUST-NOT
 * on calling the app-db core directly, 0.2.4's one-seam rule, 0.4.4's classloader
 * delegation table, 0.7.2's connection-acquisition contract, and the fidelity gates of
 * 0.10.
 */

package metabase.compat

/**
 * Everything the host gives a ported module, handed over once at initialization.
 *
 * The host constructs one instance, passes it to `ModuleHandler.init(host)`, and the module
 * keeps it. Two members, and both are capabilities the module genuinely cannot supply for
 * itself: [facade] answers questions that belong to retained code, and [appDb] yields
 * connections to a database the module does not own.
 *
 * ## Lifecycle
 *
 * Constructed by the host. Passed to `ModuleHandler.init(host)` **exactly once, before the
 * first `handle`** -- so a module may store it in a field, publish its members as beans and
 * treat both as available for the whole of its life, without a null check on the request
 * path and without any lazy-initialization dance.
 *
 * **A module never constructs one.** Not by convention -- by construction. `RingEntryPoint`
 * builds this from `BoundaryFacadeImpl` and [AppDbDataSource], and neither of those two
 * classes is on the eight-type allow-list the seam check enforces, so a module cannot name
 * either of them, cannot instantiate either of them, and therefore cannot assemble a
 * `HostServices` of its own even though this constructor is public and every compat class
 * sits on its compile classpath (AAP 0.2.4: "`compileOnly(project(":clojure-compat"))` puts
 * every compat class on the compile classpath, so this task -- not the dependency
 * declaration -- is what enforces the allow-list"). That asymmetry is deliberate and it is
 * exactly why the two capabilities arrive as an ALREADY-BUILT value: the host decides what
 * a module gets, and the decision is taken before the module runs (AAP 0.4.5, 0.9.1.1).
 *
 * The module's own configuration then exposes these members as beans and takes them by
 * constructor injection throughout, which is what lets the parity tests substitute a
 * recording [BoundaryFacade] for the real one without touching production wiring.
 *
 * ## Why it stays at two members
 *
 * `backend/clojure-compat` carries a good deal more than these two things -- the Ring entry
 * point, the Ring-to-[HostRequest] conversion, the scope guard, the OpenAPI wrapper and the
 * child-first classloader -- and **none of it is callable by a ported module** (AAP 0.9.1.1).
 * This class is the narrow window through which the only two capabilities a module
 * legitimately needs are passed. Widening it is how a facade quietly becomes an open
 * registry: a third member is a third thing a module may reach for, and the boundary is
 * then whatever the widest member allows rather than what the clause permits.
 *
 * So: no third member, no companion object, no default argument, no secondary constructor,
 * and in particular no convenience accessor that opens a `java.sql.Connection`. That last
 * one is tempting and would be wrong twice over -- it would move connection-lifecycle
 * policy into a frozen SPI type, and it would give a caller a connection with no scope,
 * which is precisely what [appDb]'s per-acquisition contract exists to prevent.
 *
 * ## Threading and lifetime
 *
 * The instance is effectively immutable and is shared by every request the module serves:
 * two `val`s, assigned once, published before the first dispatch. Reading either member is
 * thread-safe.
 *
 * The values themselves are another matter, and the distinction is worth stating because it
 * is invisible at the type level. Both read state that belongs to the CALLING THREAD --
 * [facade] the request's identity bindings, [appDb] the host's current application database
 * -- so both must be used synchronously, on the request thread the host is already
 * executing. Handing either to an executor compiles, throws nothing, and answers wrongly
 * (AAP 0.7.3). Each member's documentation states its own version of that contract.
 *
 * ## Not a `data class`
 *
 * Deliberately a plain class. Both members are identity-valued -- a facade implementation
 * and a `DataSource` neither of which defines value equality -- so a generated
 * `equals`/`hashCode` would look like it compared capabilities while comparing references.
 * A generated `copy` would be worse than useless: it is a construction site, and it would
 * let a holder mint a `HostServices` with one capability swapped out, which is the one thing
 * the lifecycle above is arranged to prevent.
 *
 * ## Verification
 *
 * The properties this type promises are asserted rather than assumed. `ModulePackagingTest`
 * initializes a module against the shaded artifact and dispatches through it, so an
 * instance of this class travels the real `init`-then-`handle` path; and the
 * module-verification suite asserts both of [appDb]'s guarantees directly -- that a query
 * issued through it follows a rebound application database, and that it blocks behind the
 * host's exclusive restore lock rather than proceeding (AAP 0.7.2, 0.10.3).
 *
 * @see BoundaryFacade for the three capabilities the [facade] member exposes.
 * @see AppDbDataSource for the implementation the [appDb] member carries at runtime.
 */
class HostServices(
    /**
     * The one interface a ported module may call for identity, authorization and collection
     * content validation; every other type in `metabase.compat` is host infrastructure and
     * is not callable by the module.
     *
     * At runtime this is compat's own implementation, which delegates each whole question to
     * retained code and returns its answer -- it never restates a retained rule in Kotlin
     * (AAP 0.2.4). The module holds it as the interface, so the parity harness can pass a
     * recording implementation in its place.
     *
     * **Call it synchronously, on the request thread.** The state it reads is thread-local:
     * the acting principal comes from dynamic bindings the session middleware established
     * for this request, not from any argument. Called from a pooled thread it sees the
     * unbound defaults and answers as it would for an anonymous caller -- nothing fails to
     * compile and nothing throws, which is why this belongs in the contract rather than in a
     * design note (AAP 0.7.3).
     *
     * It offers no database access, deliberately. Queries go through [appDb]; a query method
     * here would let a module reach the application-database core through the facade, which
     * AAP 0.9.2 forbids outright.
     */
    val facade: BoundaryFacade,
    /**
     * The host's application database, as the JDK's own `javax.sql.DataSource`.
     *
     * This is how a module obtains a connection without calling the application-database
     * core, which AAP 0.9.2 lists among the modules it MUST NOT touch: the `DataSource` is a
     * value the host hands in, not a call the module can make (AAP 0.9.1.1).
     *
     * ### Why the type is a JDK interface
     *
     * Because it is the one member of this class that has to mean the same thing on both
     * sides of a classloader boundary. The module is loaded child-first, and `javax.sql.**`
     * is on the PARENT-FIRST half of the delegation table for exactly this reason --
     * "`javax.sql.DataSource` crosses the boundary as a value" (AAP 0.4.4). Parent-first
     * delegation is what makes the parent and the child loader resolve the name to the SAME
     * `Class`, and therefore what makes this assignment legal at all. Re-typing this member
     * to anything module-local, or letting a shaded copy of the JDBC interfaces reach the
     * child loader, would produce a `ClassCastException` between two types that print with
     * the same name -- a failure that is confusing out of all proportion to its cause.
     *
     * ### What the instance actually is
     *
     * Compat's [AppDbDataSource]: a delegating `DataSource` that owns no pool, holds no
     * connection and stores no configuration. On **every** `getConnection` call it resolves
     * the host's dynamic application-database Var -- `*application-db*` in the
     * `metabase.app-db.connection` namespace (`src/metabase/app_db/connection.clj:91-94`) --
     * and asks that object for the connection. It deliberately does not use the host's
     * `data-source` accessor, which returns the raw pool (`:112-116`) and would bypass the
     * first of the two guarantees below.
     *
     * ### The two guarantees a module depends on
     *
     * **It goes through the host's acquisition lock.** The application-database record
     * implements `javax.sql.DataSource` itself and both of its `getConnection` arities take a
     * reentrant READ lock around the acquisition and release it in a `finally`
     * (`src/metabase/app_db/connection.clj:44-58`). That is the lock the host's testing API
     * holds EXCLUSIVELY while it restores the application database from a SQL dump, during
     * which nothing may reach the database; holding it prevents new acquisitions without
     * disturbing connections already open. A module that acquired from the raw pool instead
     * would keep handing out connections in the middle of a restore. Going through this
     * member inherits the gate for free.
     *
     * **Resolution is late, on purpose.** Capturing a delegate once, at context start, would
     * freeze whichever application database was current at that moment. The test harness and
     * the engine matrix both rebind that Var after boot -- the test alias runs against an
     * in-memory H2 created after boot, and the application-database matrix switches engines
     * per job -- so late resolution is precisely what makes ONE module context correct
     * across H2, PostgreSQL and MySQL (AAP 0.7.2).
     *
     * ### The obligation that follows
     *
     * Both guarantees are per-acquisition, so both are lost by caching. A module must NOT
     * cache a `java.sql.Connection`, and must not stash `appDb.connection` in a field, a
     * companion, a thread local or a pool of its own: a held connection outlives the read
     * lock that produced it and belongs to whichever database was current when it was taken.
     * Call `getConnection` per unit of work -- for the ported module that means handing this
     * `DataSource` to Exposed's `Database.connect(...)` once and scoping every statement in a
     * `transaction { }` block, so each block acquires, uses and releases within itself.
     *
     * Do not close it and do not wrap it in a second pool either. The pool belongs to the
     * host, which created it and will dispose of it, and the design's claim that the port
     * "adds no new database pool" (AAP 0.9.4) is only true while that stays so.
     */
    val appDb: javax.sql.DataSource
)
