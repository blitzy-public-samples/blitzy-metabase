(ns metabase.compat.test-bridge
  "Test-only Clojure bridge that lets a Kotlin/JUnit test drive Metabase's real test harness.

  ## Why this file exists

  Kotlin can only invoke a `clojure.lang.IFn`. Everything `metabase.test` exposes as a *macro* is
  therefore unusable from Kotlin, and the parity harness needs several of them: `with-temp`,
  `with-non-admin-groups-no-root-collection-perms`, `with-model-cleanup`, `with-premium-features`.
  Every wrapper here takes a **callback as its last argument**, so the Kotlin test passes its body as
  that callback and the macro still expands in Clojure -- which is what keeps each macro's binding and
  cleanup semantics intact.

  Two consequences of that shape are contractual rather than incidental:

  *  **Every function returns the callback's value.** A JUnit assertion runs *inside* the bound scope,
     and its result has to escape to the test.
  *  **Nothing swallows an exception.** A throw from the callback propagates, so JUnit sees the failure
     *and* the wrapped macro's own `finally` still runs.

  ## How it is loaded

  This is a plain classpath resource, not a namespace under `src/**`, and it is neither AOT-compiled
  nor published. `backend/clojure-compat/build.gradle.kts` puts `src/test/resources` on the test
  runtime classpath as the processed test-resources output of the test source set, so the resource
  `metabase/compat/test_bridge.clj` is exactly where `clojure.core/require` looks for the namespace
  `metabase.compat.test-bridge` (Clojure munges `-` to `_` in paths -- compare
  `test/metabase/premium_features/test_util.clj`, which declares
  `metabase.premium-features.test-util`). Kotlin resolves each function by NAME:

      Clojure.var(\"clojure.core\", \"require\").invoke(Clojure.read(\"metabase.compat.test-bridge\"))
      Clojure.var(\"metabase.compat.test-bridge\", \"do-with-session-principal\")

  so a rename or an arity change here is not a compile error on the Kotlin side -- it is a runtime
  `Unable to resolve var`, i.e. a test that fails for a reason unrelated to the thing under test. The
  public surface is frozen at these nine names and arities:

      do-with-session-principal/2        do-with-target-fixture/3
      do-with-api-key-principal/1        do-with-root-collection-perms-blocked/1
      do-with-group-manager-principal/1  do-with-model-cleanup/2
      do-with-nil-principal/1            archive-collection!/2
      do-with-bookmark-list-fixture/3

  The ninth exists for the differential full-response harness of AAP 0.10.2
  (`backend/module-verification/src/test/kotlin/metabase/verification/BookmarkDifferentialResponseTest.kt`),
  which needs a `GET /api/bookmark` fixture no other consumer needs: bookmark ROWS, with `created_at`
  set explicitly. [[do-with-target-fixture]] deliberately creates items and never bookmarks, and it
  creates one item rather than several, so neither it nor any composition of it can produce the
  golden dataset of AAP 0.7.1.

  Loading this namespace has no side effects beyond the `:require`s above; every harness interaction
  happens inside a function call.

  ## What Kotlin should invoke directly, with no wrapper here

  `metabase.test.initialize/initialize-if-needed!` (a variadic function that keywordizes its steps, so
  `\"db\"` works as well as `:db`), `metabase.test.data.users/user->id`,
  `metabase.permissions.core/all-users-group`, `.../grant-collection-read-permissions!`,
  `.../grant-collection-readwrite-permissions!`, and
  `metabase.premium-features.test-util/do-with-premium-features` (already a plain
  `[features thunk]`). Each is already an `IFn`; wrapping them would add a second name for one thing.

  Nothing here concerns OAuth scope. Scope is enforced at the request layer, per matched operation, by
  `ScopeGuard`, and is asserted in `RingEntryPointTest` -- conflating the two would test the wrong
  layer.

  ## Why the principal probes compose middleware instead of rebuilding a principal

  `metabase.request.session/with-current-user-fetch-user-for-id` selects exactly five aliased columns
  (`[:id :metabase-user-id]`, `[:is_superuser :is-superuser?]`, `[:is_data_analyst :is-data-analyst?]`,
  `[:locale :user-locale]`, `:settings`) and carries neither `:is-group-manager?` nor
  `:permissions-set`, both of which `do-with-current-user` binds. Reconstruction is therefore lossy,
  which is exactly why a group manager is one of the matrix principals. `mt/user-http-request` cannot
  serve as the probe either: it drives an application endpoint and returns a response, offering no
  point *inside* the bound scope at which a Kotlin comparison could run.

  So the probes compose the three real, public Ring middlewares from
  `metabase.server.middleware.session` around the callback, in production order, and run the callback
  as the innermost handler on the calling thread. Nothing is reconstructed and no principal state is
  invented.

  ## What the permission matrix should compare against

  Two oracles are equivalent, and both are consulted. `toucan2.core/select-one` on the item model
  followed by `metabase.models.interface/can-read?` / `can-write?` on the instance is what
  `BoundaryFacadeImpl` does statement for statement. `metabase.api.common/read-check` is the fuller
  oracle: it contributes the ordering the three-valued `AccessResult` reproduces -- `check-404`
  before `check-403`, so an absent row is a 404 and never a 403 -- and it publishes
  `:event/read-permission-failure` on the deny path, which the facade now reproduces as well
  (`src/metabase/api/common.clj:337-346`). Because that side effect is no longer missing from the
  Kotlin side, comparing against `read-check` no longer introduces a difference of its own, and the
  audit row it causes is itself asserted rather than excluded.

  ## Collection content validation (context for the 12 `checkAllowedContent` cases)

  `metabase.collections.models.collection/check-allowed-content` is a `defenterprise` whose OSS
  implementation is a no-op returning `true` and which declares `:feature :library`, so with the
  feature off `defenterprise` falls back to that no-op. The enterprise implementation
  (`enterprise/backend/src/metabase_enterprise/library/validation.clj:23-36`) reads the `:type` of the
  collection whose id it is given and throws `(ex-info error-message {:status-code 400})` -- the
  human-readable text is the exception *message*, and `ex-data` carries only `:status-code`. The
  messages are literal strings, not `tru`-wrapped:

  | collection `:type`  | message                                          |
  |---------------------|--------------------------------------------------|
  | `\"library\"`         | `Cannot add anything to the Library collection`   |
  | `\"library-data\"`    | `Can only add tables to the 'Data' collection`    |
  | `\"library-metrics\"` | `Can only add metrics to the 'Metrics' collection`|
  | anything else, or a `nil` id | no throw -- the check returns `true`    |

  The fourth message the enterprise namespace can throw, `Tables can only be added to 'Data'
  collections`, is gated on `(= content-type :table)` and can never fire here: the bookmarks call site
  passes the fixed keyword `:model/CollectionBookmark`
  (`src/metabase/bookmarks/models/bookmark.clj:189-195`). So the 12 cases are four collection shapes
  (the three Library types plus an ordinary collection) times three feature conditions (enterprise
  with `:library`, enterprise without it, and the OSS no-op). Drive the collection shape through
  [[do-with-target-fixture]]'s three `collection-type-*` states and the feature condition through
  `do-with-premium-features` -- this namespace adds no function for it.

  ## Parallelism

  [[do-with-model-cleanup]] and [[do-with-root-collection-perms-blocked]] delegate to helpers that
  call `mb.hawk.parallel/assert-test-is-not-parallel`, and both mutate global rows. The consuming
  JUnit test must not run them concurrently within one JVM.

  No user-specified rules were provided for this project -- `review_rules` reports exactly that -- so
  no rule governs this file. What binds instead is the AAP: 0.9.2's Interop Boundary clause (facade
  behaviour verified identical to native Clojure calls), 0.7.3's prohibition on reconstructing a
  principal, 0.9.1.2's harness-and-alias authority, and 0.10.2's zero-discrepancy threshold."
  (:require
   [clojure.string :as str]
   [metabase.api-keys.core :as api-key]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.initialization-status.core :as init-status]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.test-util :as premium-features.test-util]
   [metabase.request.session :as request.session]
   [metabase.server.middleware.session :as mw.session]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.initialize :as initialize]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.secret :as u.secret]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp])
  (:import
   (java.time OffsetDateTime ZoneOffset)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Kotlin argument coercion                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- ->keyword
  "Coerce a value handed over from Kotlin into a keyword.

  Kotlin has no keyword literal, so every enumerated argument arrives as a `String`. Accepts a
  keyword unchanged, tolerates a leading `:` on a string, lower-cases, and maps `_` to `-` so a
  Kotlin enum name (`TARGET_ABSENT`) and a Clojure-style name (`target-absent`) both land on the same
  keyword. Anything else is a programming error and throws rather than degrading into a keyword
  nothing will match."
  [x]
  (cond
    (keyword? x)
    x

    (string? x)
    (-> x
        (cond-> (str/starts-with? x ":") (subs 1))
        ;; `u/lower-case-en` rather than `clojure.string/lower-case`: the latter is locale-dependent,
        ;; and the `:dev`/`:test` aliases pin `-Duser.language=en` precisely because the repository
        ;; does not want locale-sensitive case handling deciding anything.
        u/lower-case-en
        (str/replace "_" "-")
        keyword)

    :else
    (throw (ex-info (format "Cannot coerce %s to a keyword; expected a String or a keyword."
                            (pr-str x))
                    {:value x, :class (some-> x class .getName)}))))

(defn- ->model-keyword
  "Coerce a value handed over from Kotlin into a model or column keyword, e.g.
  `\"model/BookmarkOrdering\"` or `\":model/BookmarkOrdering\"` to `:model/BookmarkOrdering`.

  Unlike [[->keyword]] this preserves case and `_`, because model names are CamelCase
  (`:model/BookmarkOrdering`) and column names use underscores (`:updated_at`)."
  [x]
  (cond
    (keyword? x)
    x

    (string? x)
    (keyword (cond-> x (str/starts-with? x ":") (subs 1)))

    :else
    (throw (ex-info (format "Cannot coerce %s to a model keyword; expected a String or a keyword."
                            (pr-str x))
                    {:value x, :class (some-> x class .getName)}))))

(defn- ->vector
  "Coerce a value handed over from Kotlin into a Clojure vector.

  A Kotlin `List` arrives as a `java.util.List`, which is **not** `clojure.lang.Sequential`, so a bare
  `sequential?` test would silently reject it. Clojure's own collections are `java.util.Collection`
  too, so one branch covers both. A lone String or keyword is wrapped, and `nil` becomes empty."
  [x]
  (cond
    (nil? x)                           []
    (or (string? x) (keyword? x))      [x]
    (instance? java.util.Collection x) (vec x)
    (sequential? x)                    (vec x)
    :else                              [x]))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Harness bootstrap                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private authenticable-test-users
  "The test users that can actually authenticate, in the order their session tokens are warmed.

  `metabase.test.data.users/usernames` also contains `:trashbird`, which is deliberately absent here:
  its user row is `:active false`, and the session lookup query filters on `[:= :user.is_active true]`
  (`src/metabase/server/middleware/session.clj:114-149`), so no session for it can ever resolve."
  [:rasta :crowberto :lucky])

(defn- ensure-harness!
  "Bring the Metabase test harness up far enough for this namespace's probes to work. Idempotent, and
  called by every public function here rather than at load time.

  Three steps, each of which is load-bearing:

  1.  `initialize-if-needed! :db :test-users` -- Liquibase-creates the application database and the
      four test users. Nothing here creates a table by hand: the schema has to come from the real
      migrations, which is also what keeps the Exposed table definitions in `backend/bookmarks`
      honest.
  2.  Complete the initialization status. `current-user-info-for-session` and
      `current-user-info-for-api-key` both refuse to resolve a principal unless
      `(init-status/complete?)`, and the only thing that sets it is the `:web-server` initialization
      step. Without this, every session and API-key probe would return an anonymous principal --
      silently, with no error anywhere. Setting the flag directly is the cheap, precedented fix
      (`test/metabase/server/middleware/session_test.clj:36`,
      `test/metabase/server/middleware/session_oauth_test.clj:24`); it avoids starting a Jetty server
      and binding a port, which this bridge has no use for. A consumer that genuinely needs the test
      web server can call `initialize-if-needed!` with `:web-server` itself.
  3.  Warm the session tokens, but only outside a transaction. `metabase.test.data.users/username->token`
      caches its token in an atom while `authenticate!` inserts the backing `:model/Session` row -- so
      if the very first call happened inside a `with-temp` transaction, the row would be rolled back
      while the cache kept the now-invalid token. Warming here, at the outermost bridge call and
      before any `with-temp` opens a transaction, keeps that from arising;
      [[do-with-session-principal]] additionally recovers from it if it does."
  []
  (initialize/initialize-if-needed! :db :test-users)
  (when-not (init-status/complete?)
    (init-status/set-complete!))
  (when-not (mdb/in-transaction?)
    (doseq [username authenticable-test-users]
      (test.users/username->token username)))
  nil)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Real middleware composition                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private probe-request-method
  "Request method used by the probe requests. Nothing in the authentication path dispatches on it; it
  is set so the request map is a realistic Ring request rather than a fragment."
  :get)

(def ^:private probe-request-uri
  "URI used by the probe requests. Only `current-user-info-for-mcp-ui-credential` reads `:uri`, and
  only when nothing else authenticated; `/api/bookmark` is not on its allow-list, so an MCP-UI
  credential can never be what resolves one of these probes."
  "/api/bookmark")

(defn- probe-request
  "Build the Ring request the session middleware expects, carrying `headers` (string keys, lower-cased,
  exactly as Ring normalizes them)."
  [headers]
  {:request-method probe-request-method
   :uri            probe-request-uri
   :headers        headers})

(defn- invoke-session-stack
  "Compose the three real, public session middlewares around `body-fn` and invoke the result on
  `request`, returning whatever `body-fn` returned.

  The composition is production's, outermost first:

      wrap-session-key -> wrap-current-user-info -> bind-current-user -> body-fn

  matching the order `src/metabase/server/handler.clj` applies (`wrap-session-key` runs first, then
  `wrap-current-user-info`, then `bind-current-user`). All three are ordinary 3-arity Ring
  middlewares, so the handler is invoked as `[request respond raise]`.

  `body-fn` receives the **merged** request -- the one `wrap-current-user-info` has already annotated
  with `:metabase-user-id` and friends -- so a caller can tell whether a principal was resolved
  *before* deciding to run the test callback. It runs on the calling thread, inside the bindings
  `bind-current-user` established.

  Exceptions are deliberately not caught: a throw from `body-fn` propagates out through the
  middlewares' `binding` frames, which unwind correctly, and reaches JUnit with its stack intact. A
  `raise`d throwable -- which these middlewares do not produce, but the arity requires -- is captured
  and rethrown so it cannot be swallowed."
  [request body-fn]
  (let [responded (volatile! ::no-response)
        raised    (volatile! nil)
        handler   (-> (fn [merged-request respond _raise]
                        (respond (body-fn merged-request)))
                      mw.session/bind-current-user
                      mw.session/wrap-current-user-info
                      mw.session/wrap-session-key)]
    (handler request
             (fn [response] (vreset! responded response))
             (fn [throwable] (vreset! raised throwable)))
    (when-let [^Throwable throwable @raised]
      (throw throwable))
    (let [response @responded]
      (when (= ::no-response response)
        (throw (ex-info (str "The composed session middleware never responded. This should be "
                             "impossible: all three middlewares are synchronous.")
                        {:request (select-keys request [:request-method :uri])})))
      response)))

(defn- run-when-authenticated
  "Invoke [[invoke-session-stack]] on `request`, calling `f` only if the middleware actually resolved a
  principal.

  Returns `[::authenticated <value of (f)>]` or `[::unauthenticated nil]`. The wrapping vector is what
  lets a caller distinguish the two outcomes even when `f` legitimately returns `nil` or a keyword,
  and checking `:metabase-user-id` before calling `f` is what guarantees the callback runs **at most
  once** across a retry."
  [request f]
  (invoke-session-stack
   request
   (fn [merged-request]
     (if (:metabase-user-id merged-request)
       [::authenticated (f)]
       [::unauthenticated nil]))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Principal probes                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- ->test-user-name
  "Coerce and validate a test-user argument, failing loudly on the two mistakes that would otherwise
  surface as a mysterious anonymous principal."
  [user-kw]
  (let [username (->keyword user-kw)]
    (when-not (contains? test.users/usernames username)
      (throw (ex-info (format "Unknown test user %s. Valid users are %s."
                              (pr-str user-kw)
                              (pr-str (vec (sort test.users/usernames))))
                      {:user user-kw, :valid-users (set test.users/usernames)})))
    (when (= :trashbird username)
      (throw (ex-info (str "`:trashbird` cannot authenticate: its user row is `:active false`, and the "
                           "session lookup query filters on `[:= :user.is_active true]`. Use `:lucky` as "
                           "the matrix's no-access principal -- it is a plain, active non-admin.")
                      {:user username, :suggested-user :lucky})))
    username))

(defn do-with-session-principal
  "Establish `user-kw` as the acting principal by composing the **real** session middleware, then call
  `f` (a no-argument callback) as the innermost handler on the calling thread. Returns `f`'s value.

  This is the probe AAP 0.7.3 requires: the callback runs under the same `current-user-info` a real
  request would carry -- `metabase.api.common/*current-user-id*` equals `(mt/user->id user-kw)`
  inside it -- because the middleware resolved it from a genuine `:model/Session` row rather than from
  a rebuilt map. Nothing is reconstructed.

  `user-kw` may be a keyword or the equivalent String, and is one of:

  | user          | role                                                                    |
  |---------------|-------------------------------------------------------------------------|
  | `:rasta`      | plain non-admin; the principal the retained bookmarks tests drive        |
  | `:crowberto`  | superuser                                                               |
  | `:lucky`      | plain non-admin -- **this is the matrix's \"no-access user\"**             |
  | `:trashbird`  | rejected with an explanation: `:active false`, so it cannot authenticate |

  The session key comes from `metabase.test.data.users/username->token`, which caches per user and
  inserts the backing `:model/Session` row, and is passed in the `x-metabase-session` header exactly
  as production does. No API key is set on the request: precedence is session > API key > bearer >
  MCP-UI, so a session key would simply win and the API-key channel would go untested.

  If the middleware resolves no principal -- the one realistic cause being a cached token whose
  `:model/Session` row was rolled back with a `with-temp` transaction -- the cache is cleared and the
  attempt is repeated once. The callback is never invoked for an unauthenticated attempt, so it still
  runs at most once. A second failure throws with the diagnosis rather than handing the callback a
  silently anonymous principal."
  {:arglists '([user-kw f])}
  [user-kw f]
  (ensure-harness!)
  (let [username (->test-user-name user-kw)]
    (loop [attempt 0]
      (let [token             (test.users/username->token username)
            [outcome value]   (run-when-authenticated (probe-request {"x-metabase-session" token}) f)]
        (cond
          (= ::authenticated outcome)
          value

          (zero? attempt)
          (do
            ;; The cached token's Session row is gone -- almost always because it was created inside a
            ;; `with-temp` transaction that has since rolled back. Re-authenticate and try once more.
            (test.users/clear-cached-session-tokens!)
            (recur (inc attempt)))

          :else
          (throw (ex-info (format (str "Could not establish a session principal for %s after clearing the "
                                       "cached session tokens. The application database and test users are "
                                       "initialized and the initialization status is complete, so the "
                                       "remaining causes are an inactive user row or a `:model/Session` row "
                                       "that is not visible from this connection.")
                                  username)
                          {:user username, :attempts (inc attempt)})))))))

(def ^:private api-key-principal-user
  "The test user the API-key principal authenticates as.

  `:rasta` deliberately, so the API-key leg of the matrix differs from the `:rasta` session leg in the
  authentication *channel* alone -- which is the only difference the 30 API-key `checkRead` cases are
  there to measure."
  :rasta)

(defn do-with-api-key-principal
  "Establish an API-key principal -- `:rasta`, authenticated through the `x-api-key` header -- by the
  same middleware composition [[do-with-session-principal]] uses, then call `f` (a no-argument
  callback) inside it. Returns `f`'s value.

  Serves the 30 `checkRead`-only cases of AAP 0.9.1.1. There is no write arity and no group-manager
  variant, because an API-key principal cannot be a group manager.

  A real `:model/ApiKey` row is created for the duration, keyed by the production generator
  `metabase.api-keys.core/generate-key`, so no credential literal exists anywhere in this file and the
  key is guaranteed to satisfy `:metabase.api-keys.schema/key.raw` (`mb_`-prefixed, long enough). The
  row lives inside `with-temp`, which is why this belongs in the bridge at all: `with-temp` is a
  macro. `-Dmb.api.key` is emphatically **not** the credential to use here -- that setting is the
  static key for `/notify/` endpoints, read from `X-Metabase-Apikey` by
  `metabase.server.middleware.auth/wrap-static-api-key`, and using it would leave every case silently
  unauthenticated.

  No session key is set on the request, because session authentication takes precedence over API-key
  authentication and would decide the principal instead."
  {:arglists '([f])}
  [f]
  (ensure-harness!)
  (let [user-id    (test.users/user->id api-key-principal-user)
        key-secret (api-key/generate-key)
        raw-key    (u.secret/expose key-secret)]
    (mt/with-temp [:model/ApiKey _ {:name                  (format "test-bridge api key %s" (random-uuid))
                                    :user_id               user-id
                                    :creator_id            user-id
                                    :updated_by_id         user-id
                                    ::api-key/unhashed-key key-secret}]
      (let [[outcome value] (run-when-authenticated (probe-request {"x-api-key" raw-key}) f)]
        (if (= ::authenticated outcome)
          value
          (throw (ex-info (str "The API-key principal did not authenticate. The `:model/ApiKey` row is "
                               "created inside this transaction and the raw key is sent in the `x-api-key` "
                               "header, so a failure here means the key did not match its stored hash or "
                               "the key's user is not active.")
                          {:user-id user-id})))))))

(def ^:private group-manager-principal-user
  "The test user the group-manager principal authenticates as. `:rasta` again, so this principal
  differs from the plain `:rasta` session principal in `*is-group-manager?*` alone -- membership of a
  brand-new group with no granted permissions changes nothing else."
  :rasta)

(defn do-with-group-manager-principal
  "Establish a **group manager** principal and call `f` (a no-argument callback) inside it. Returns
  `f`'s value. `metabase.api.common/*is-group-manager?*` is `true` inside the callback.

  Three things have to be true at once for that flag to bind, and this function owns all three:

  1.  A `:model/PermissionsGroupMembership` row with `:is_group_manager true` exists for the user. A
      temporary group is created for it. `metabase.test.data.users/do-with-group-for-user` is *not*
      sufficient on its own -- it creates a group and a membership but never sets the flag.
  2.  The `:advanced-permissions` premium feature is enabled. The session lookup query only selects
      `[:pgm.is_group_manager :is-group-manager?]` when `enable-advanced-permissions?` is true
      (`src/metabase/server/middleware/session.clj:114-149`, passed from premium features at `:221`).
      Without it `*is-group-manager?*` binds `(boolean nil)` -- `false` -- and this principal collapses
      into a plain session, silently defeating the reason it is in the matrix. The feature is
      therefore wrapped **internally**, so a caller cannot forget it. Wrapping it again on the outside
      is harmless.
  3.  The principal is established by session composition, not reconstruction --
      `with-current-user-fetch-user-for-id` does not fetch `:is-group-manager?` at all, so a rebuilt
      principal would drop precisely the flag under test.

  Note that the group and membership are created inside a `with-temp` transaction, so they are rolled
  back afterwards and no group survives the callback."
  {:arglists '([f])}
  [f]
  (ensure-harness!)
  (let [user-id (test.users/user->id group-manager-principal-user)]
    (premium-features.test-util/do-with-premium-features
     #{:advanced-permissions}
     (fn []
       (mt/with-temp [:model/PermissionsGroup group {:name (format "test-bridge group %s" (random-uuid))}
                      :model/PermissionsGroupMembership _ {:group_id         (u/the-id group)
                                                           :user_id          user-id
                                                           :is_group_manager true}]
         (do-with-session-principal group-manager-principal-user f))))))

(def ^:private anonymous-current-user-info
  "The current-user-info value production passes for a caller with no credentials.

  `bind-current-user` hands `do-with-current-user` the **request map itself**, and for a credential-less
  request `merge-current-user-info` merges nothing into it: no `:metabase-user-id`, no
  `:is-superuser?`, no `:permissions-set`, and no `:embedding/auth-method` either, since the
  auth-method is `nil` when nothing authenticated. So a credential-less probe request *is* that value,
  bit for bit."
  (probe-request {}))

(defn do-with-nil-principal
  "Call `f` (a no-argument callback) with **no** principal bound, and return its value.
  `metabase.api.common/*current-user-id*` is `nil` inside the callback, deterministically, whatever was
  bound outside it, and every other principal binding holds exactly what a credential-less request
  binds.

  This is the one case that cannot be produced by resolving a session, because the point of the case is
  the absence of one. It is therefore also the **only** sanctioned use of
  `metabase.request.session/do-with-current-user` in this pilot (AAP 0.5.2's test-only allow-list, AAP
  0.7.3).

  ## Why the argument is a credential-less request map and not `nil`

  `do-with-current-user` advertises `[:maybe ::request.schema/current-user-info]`, so `nil` is accepted
  -- but accepting it and surviving it are different things. It binds

      *current-user-permissions-set* (delay (current-user-info->permissions-set current-user-info))

  and `current-user-info->permissions-set` is an `mu/defn-` whose parameter schema is
  `::request.schema/current-user-info` **without** a `:maybe` wrapper
  (`src/metabase/request/session.clj:31-33`). Passing `nil` therefore binds a delay that throws
  `Invalid input: [\"invalid type, got: nil\"]` the moment anything derefs it -- and `can-read?` derefs
  it on the first permission check, by way of `mi/current-user-permissions-set`. Verified: with `nil`,
  every permission case for this principal dies with a Malli input error rather than returning a
  result, which would take 60 of the matrix's 342 cases with it.

  Passing the credential-less request map instead is not a workaround but the production value:
  `bind-current-user` passes the request map, and for an unauthenticated request that map carries no
  identity keys at all. The resulting bindings are `*current-user-id*` `nil`, `*is-superuser?*`,
  `*is-group-manager?*` and `*is-data-analyst?*` `false`, `*current-user*` a delay over `nil`, and
  `*current-user-permissions-set*` a delay yielding `nil` -- which is what an anonymous request gets in
  production, so a permission check under it denies rather than throws.

  Use this for the `nil`-principal row of the permission matrix, and for the assertion that
  `BoundaryFacade/currentUserId` returns `null` off the bound thread."
  {:arglists '([f])}
  [f]
  (ensure-harness!)
  (request.session/do-with-current-user anonymous-current-user-info f))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Collection mutation                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-root-collection-perms-blocked
  "Run `f` (a no-argument callback) with Root Collection permissions removed from every non-admin group,
  and return its value. The Clojure equivalent of
  `mt/with-non-admin-groups-no-root-collection-perms`, which is a macro and therefore unreachable from
  Kotlin.

  Delegates to `metabase.test.util/do-with-non-admin-groups-no-collection-perms`, which is already
  `[collection f]`; the macro's own expansion is exactly this call with
  `metabase.collections.models.collection/root-collection`. Its `finally` re-grants Root Collection
  readwrite to every non-admin, non-tenant group, so the cleanup survives a throw from the callback --
  do not catch anything here.

  Two properties matter to a caller. It asserts the current test is not `^:parallel`, so the consuming
  JUnit test must not run it concurrently within one JVM. And because a Collection copies its parent's
  permissions when it is inserted, a temporary collection created **inside** this scope starts with no
  permissions for non-admin groups at all -- which is what makes the deny and grant states of
  [[do-with-target-fixture]] mean anything, and is why the retained
  `bookmark-requires-only-read-perms-test` wraps its fixture the same way."
  {:arglists '([f])}
  [f]
  (ensure-harness!)
  (tu/do-with-non-admin-groups-no-collection-perms collection/root-collection f))

(defn archive-collection!
  "Archive (`archived?` truthy) or un-archive (falsey) the collection with id `collection-id`, and
  return the collection's persisted `:archived` flag afterwards as a Boolean.

  This wrapper exists because `collection/archive-or-unarchive-collection!` takes a full **instance** --
  its first parameter is `CollectionWithLocationAndIDOrRoot`, a map carrying `:location` and `:id`, not
  an id -- so a Kotlin caller holding only an id cannot invoke it. The instance is selected here and
  passed through.

  It also has to run as an administrator, which is not obvious from the signature:
  `archive-collection!` opens with `(api/check-403 (perms/set-has-full-permissions-for-set? ...))`, so
  called under the matrix's non-admin principal it would throw a 403 instead of building the fixture
  state. The call is therefore made inside [[do-with-session-principal]] for `:crowberto` -- real
  middleware composition, so no principal is reconstructed and no further use of
  `do-with-current-user` is needed. That binding is nested and restored, so the caller's own principal
  is untouched. The repository's own non-HTTP helper does the same thing
  (`test/metabase/collections/models/collection_test.clj:163-169`); the retained bookmarks test trashes
  over HTTP as `:crowberto` instead, which is the cross-endpoint form that lives in
  `backend/module-verification`.

  Archiving a collection archives its contents too, which is precisely the state the
  `parent-collection-archived` fixture wants. Un-archiving only works on a collection that was
  archived as a unit -- `unarchive-collection!` asserts `:archive_operation_id` -- so pass `false`
  only to reverse an archive this function performed."
  {:arglists '([collection-id archived?])}
  [collection-id archived?]
  (ensure-harness!)
  (let [collection (or (t2/select-one :model/Collection :id collection-id)
                       (throw (ex-info (format "No collection with id %s to archive." (pr-str collection-id))
                                       {:collection-id collection-id})))]
    (do-with-session-principal
     :crowberto
     (fn []
       (collection/archive-or-unarchive-collection! collection {:archived (boolean archived?)})))
    (boolean (t2/select-one-fn :archived :model/Collection :id collection-id))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Target fixtures                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private target-models
  "The five bookmark targets, keyed by the string form Kotlin's `TargetKind` lower-cases to, and mapped
  to the **item** model -- `:model/Card`, never `:model/CardBookmark`.

  Taken from the private `lookup` map at `src/metabase/bookmarks/api.clj:25-31`, which is also what the
  retained create path read-checks (`:54`). `toucan2.core/select-one` and
  `metabase.models.interface/can-read?` dispatch on these models, so a fixture that created a bookmark
  row instead of an item would authorize the caller against their own bookmark rather than against the
  thing it points at."
  {"card"        :model/Card
   "dashboard"   :model/Dashboard
   "collection"  :model/Collection
   "document"    :model/Document
   "exploration" :model/Exploration})

(def ^:private collection-type-states
  "The additive fixture states that give the target collection a Library `:type`, mapped to the `:type`
  value each sets.

  These exist for the 12 `checkAllowedContent` cases of AAP 0.9.1.1, which need the three Library
  collection types plus an ordinary collection; the ordinary case is any of the permission states
  below. They are valid for the `\"collection\"` target kind only, because inserting a Card or a
  Dashboard into a Library collection is itself refused by `check-allowed-content` when the `:library`
  feature is on -- the fixture would fail for the wrong reason."
  {:collection-type-library         collection/library-collection-type
   :collection-type-library-data    collection/library-data-collection-type
   :collection-type-library-metrics collection/library-metrics-collection-type})

(def ^:private permission-states
  "The six matrix states of AAP 0.9.1.1, as a set. Each is documented on [[do-with-target-fixture]]."
  #{:target-absent
    :present-no-permissions
    :collection-read-granted
    :collection-readwrite-granted
    :root-collection-blocked
    :parent-collection-archived})

(def ^:private fixture-states
  "Every state [[do-with-target-fixture]] accepts."
  (into permission-states (keys collection-type-states)))

(def ^:private states-starting-from-no-collection-perms
  "States whose fixture must be built with Root Collection permissions removed.

  A Collection copies its parent's permissions on insert, so a temporary collection created at the
  Root Collection normally inherits the readwrite access every group has there -- which would make
  `present-no-permissions` resolve to *Allowed*. Building these fixtures inside
  [[do-with-root-collection-perms-blocked]] is what makes the deny state deny and makes an explicit
  grant the only source of access.

  `target-absent` is excluded because it creates nothing, and `parent-collection-archived` is excluded
  deliberately: the retained test that motivates it
  (`bookmark-hidden-when-parent-collection-trashed-test`) runs with ordinary Root Collection
  permissions, so removing them here would substitute a permission failure for the archived state
  under test."
  #{:present-no-permissions
    :collection-read-granted
    :collection-readwrite-granted
    :root-collection-blocked})

(defn- ->target-kind
  "Coerce and validate a target-kind argument, returning the canonical lower-case String."
  [target-kind]
  (let [kind (name (->keyword target-kind))]
    (when-not (contains? target-models kind)
      (throw (ex-info (format "Unknown target kind %s. Valid kinds are %s."
                              (pr-str target-kind)
                              (pr-str (vec (sort (keys target-models)))))
                      {:target-kind target-kind, :valid-kinds (set (keys target-models))})))
    kind))

(defn- ->fixture-state
  "Coerce and validate a fixture-state argument for `target-kind`, returning the state keyword."
  [state target-kind]
  (let [state (->keyword state)]
    (when-not (contains? fixture-states state)
      (throw (ex-info (format "Unknown fixture state %s. Valid states are %s."
                              (pr-str state)
                              (pr-str (vec (sort fixture-states))))
                      {:state state, :valid-states fixture-states})))
    (when (and (contains? collection-type-states state)
               (not= "collection" target-kind))
      (throw (ex-info (format (str "Fixture state %s sets a Library collection `:type` and is therefore "
                                   "only valid for the \"collection\" target kind, not %s: inserting an "
                                   "item into a Library collection is refused by check-allowed-content.")
                              (pr-str state)
                              (pr-str target-kind))
                      {:state state, :target-kind target-kind})))
    state))

(defn- fixture-name
  "A recognisable, unique name for a fixture row, so a row that escapes cleanup is traceable to this
  bridge rather than looking like production data."
  [kind]
  (format "test-bridge %s %s" kind (random-uuid)))

(defn- absent-id
  "An id of `model` that resolves to no row: one past the current maximum, or 1 for an empty table.

  Preferred over deleting a row that was just created, which would leave the outcome dependent on
  whether the engine reuses a rolled-back identity value."
  [model]
  (inc (long (or (:max-id (t2/select-one [model [[:max :id] :max-id]])) 0))))

(defn- require-governing-collection
  "The governing collection is the one whose permissions decide access to the target: the item's
  containing collection for an item target, and the target itself for a collection target. A state
  that grants or archives needs one."
  [state governing-collection-id]
  (or governing-collection-id
      (throw (ex-info (format "Fixture state %s needs a governing collection, but the target is in the Root Collection."
                              (pr-str state))
                      {:state state}))))

(defn- do-with-target-item
  "Create the fixture rows for `target-kind` and call `(f target-id governing-collection-id)`, returning
  its value.

  Five literal `with-temp` forms, one per target kind, because `with-temp` is a macro and needs its
  model keywords at macro-expansion time -- a runtime value cannot be spliced into its bindings
  vector.

  Every kind but `\"collection\"` gets a container collection and the item inside it, matching the
  shapes the retained tests use (`test/metabase/bookmarks/api_test.clj`: a Card carries `:name`,
  `:display` and `:collection_id`; a Dashboard, Document and Exploration carry `:name` and
  `:collection_id`, with `with-temp-defaults` supplying everything else). For `\"collection\"` the
  target *is* a collection, so one row serves as both target and governing collection, and
  `collection-type` gives it a Library `:type` when the state asks for one.

  When `at-root?` is true the item is created in the Root Collection (`:collection_id nil`) and there
  is no governing collection; the container collection is still created so the fixture shape does not
  change, and it is harmless because nothing points at it.

  Everything happens inside `with-temp`, hence inside a transaction that rolls back afterwards -- no
  row survives the callback. Note that `with-temp-defaults` for `:model/Card` resolves `(data/id)`,
  which initializes the test-data database, so the first card fixture in a JVM is markedly slower than
  the rest."
  [target-kind collection-type at-root? f]
  (case target-kind
    "collection"
    (mt/with-temp [:model/Collection {collection-id :id} {:name (fixture-name "collection")
                                                          :type collection-type}]
      (f collection-id collection-id))

    "card"
    (mt/with-temp [:model/Collection {collection-id :id} {:name (fixture-name "collection")}
                   :model/Card       {card-id :id}       {:name          (fixture-name "card")
                                                          :display       "area"
                                                          :collection_id (when-not at-root? collection-id)}]
      (f card-id (when-not at-root? collection-id)))

    "dashboard"
    (mt/with-temp [:model/Collection {collection-id :id} {:name (fixture-name "collection")}
                   :model/Dashboard  {dashboard-id :id}  {:name          (fixture-name "dashboard")
                                                          :collection_id (when-not at-root? collection-id)}]
      (f dashboard-id (when-not at-root? collection-id)))

    "document"
    (mt/with-temp [:model/Collection {collection-id :id} {:name (fixture-name "collection")}
                   :model/Document   {document-id :id}   {:name          (fixture-name "document")
                                                          :collection_id (when-not at-root? collection-id)}]
      (f document-id (when-not at-root? collection-id)))

    "exploration"
    (mt/with-temp [:model/Collection  {collection-id :id}  {:name (fixture-name "collection")}
                   :model/Exploration {exploration-id :id} {:name          (fixture-name "exploration")
                                                            :collection_id (when-not at-root? collection-id)}]
      (f exploration-id (when-not at-root? collection-id)))))

(defn- apply-fixture-state!
  "Apply the mutation a state calls for, once the fixture rows exist. Returns nil.

  `present-no-permissions` and `root-collection-blocked` need none: the surrounding
  [[do-with-root-collection-perms-blocked]] scope, plus where the item was placed, already produced
  them. The three `collection-type-*` states need none either -- the `:type` was set at insert."
  [state governing-collection-id]
  (case state
    :collection-read-granted
    (perms/grant-collection-read-permissions!
     (perms/all-users-group)
     (require-governing-collection state governing-collection-id))

    :collection-readwrite-granted
    (perms/grant-collection-readwrite-permissions!
     (perms/all-users-group)
     (require-governing-collection state governing-collection-id))

    :parent-collection-archived
    (archive-collection! (require-governing-collection state governing-collection-id) true)

    nil)
  nil)

(defn- fixture-context
  "The context map handed to the fixture callback. A Clojure map is a `java.util.Map`, so Kotlin reads
  it directly; the keys are Strings for the same reason. Ids are whatever the application database
  returns for an integer primary key -- read them as `java.lang.Number` and call `toLong()`."
  [target-kind state target-id governing-collection-id collection-type]
  {"target-kind"     target-kind
   "state"           (name state)
   "target-id"       target-id
   "collection-id"   governing-collection-id
   "collection-type" collection-type})

(defn do-with-target-fixture
  "Build the fixture for one cell of the permission matrix and call `(f ctx)` with a context map,
  returning its value.

  `target-kind` is one of `\"card\"`, `\"dashboard\"`, `\"collection\"`, `\"document\"` or
  `\"exploration\"` -- Kotlin's `TargetKind` name in any case, since the argument is lower-cased. The
  fixture creates the **item**, never a bookmark row.

  `state` is one of the following. The three `AccessResult` values a permission check can return are
  all reachable, which is the point of the set:

  | state                          | what it builds                                                                          | typical result |
  |--------------------------------|-----------------------------------------------------------------------------------------|----------------|
  | `target-absent`                | nothing at all; `\"target-id\"` is one past the model's current maximum id                 | `NotFound`     |
  | `present-no-permissions`       | the item in a fresh collection built with no Root Collection permissions to inherit      | `Denied`       |
  | `collection-read-granted`      | the same, then collection **read** granted to the All Users group                        | `Allowed` read, `Denied` write |
  | `collection-readwrite-granted` | the same, then collection **readwrite** granted to the All Users group                   | `Allowed`      |
  | `root-collection-blocked`      | the item in the Root Collection, with Root Collection permissions removed                | `Denied`       |
  | `parent-collection-archived`   | the item in a collection that is then archived into the trash, with permissions untouched| engine of record: compare, do not assume |
  | `collection-type-library`      | a collection whose `:type` is `\"library\"` (`\"collection\"` kind only)                     | for `checkAllowedContent` |
  | `collection-type-library-data` | a collection whose `:type` is `\"library-data\"` (`\"collection\"` kind only)                | for `checkAllowedContent` |
  | `collection-type-library-metrics` | a collection whose `:type` is `\"library-metrics\"` (`\"collection\"` kind only)          | for `checkAllowedContent` |

  The \"typical result\" column is orientation, not a specification. The parity test asserts the
  facade against a native call on the *same* fixture, so it never needs to predict either.

  The context map carries String keys:

  | key                | value                                                                                  |
  |--------------------|----------------------------------------------------------------------------------------|
  | `\"target-id\"`      | the id to pass to `checkRead` / `checkWrite`; a `Number`                                |
  | `\"collection-id\"`  | the governing collection's id -- the item's container, or the target itself for a collection target; `null` when the target sits in the Root Collection or nothing was created |
  | `\"target-kind\"`    | the canonical target kind String                                                        |
  | `\"state\"`          | the canonical state String                                                              |
  | `\"collection-type\"`| the Library `:type` for a `collection-type-*` state, otherwise `null`                   |

  Pass `\"collection-id\"` to `checkAllowedContent` for the content-validation cases; for a
  `collection-type-*` state it is the Library-typed collection itself, which is what the retained
  `before-insert` hook on `:model/CollectionBookmark` passes.

  Everything is created inside `with-temp`, so it runs in a transaction that rolls back when the
  callback returns and no row outlives the call. An unknown target kind or state throws with the list
  of valid values, so a typo on the Kotlin side fails loudly instead of quietly building the wrong
  fixture.

  Either nesting order works -- fixture outside the principal scope or inside it -- and both are
  covered. Prefer building the fixture **outside**, though: `*current-user-permissions-set*` is a delay
  realized once per binding, so a grant made after something in the same principal scope has already
  derefed it would not be visible. Nothing in this fixture derefs it, which is why the inner order
  works today; building outside makes that independent of what else the callback does first."
  {:arglists '([target-kind state f])}
  [target-kind state f]
  (ensure-harness!)
  (let [kind            (->target-kind target-kind)
        state           (->fixture-state state kind)
        model           (get target-models kind)
        collection-type (get collection-type-states state)
        build           (fn []
                          (if (= :target-absent state)
                            (f (fixture-context kind state (absent-id model) nil nil))
                            (do-with-target-item
                             kind
                             collection-type
                             (= :root-collection-blocked state)
                             (fn [target-id governing-collection-id]
                               (apply-fixture-state! state governing-collection-id)
                               (f (fixture-context kind state target-id governing-collection-id
                                                   collection-type))))))]
    (if (contains? states-starting-from-no-collection-perms state)
      (do-with-root-collection-perms-blocked build)
      (build))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Bookmark list fixtures                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private bookmark-models
  "The five bookmark-row models and the item-id column each carries, keyed by target kind.

  Taken from the private `lookup` map at `src/metabase/bookmarks/api.clj:25-31`, which is where the
  retained create path reads both halves (`:55-58`). The column name is part of the contract rather
  than an implementation detail: it is a top-level key of the `POST` response row, so a fixture that
  wrote the wrong column would produce a response the harness would then compare against itself."
  {"card"        {:model :model/CardBookmark        :column :card_id}
   "dashboard"   {:model :model/DashboardBookmark   :column :dashboard_id}
   "collection"  {:model :model/CollectionBookmark  :column :collection_id}
   "document"    {:model :model/DocumentBookmark    :column :document_id}
   "exploration" {:model :model/ExplorationBookmark :column :exploration_id}})

(def ^:private ^OffsetDateTime list-fixture-created-at-base
  "The instant every fixture bookmark's `created_at` is derived from, by subtracting its
  `created-at-offset` in seconds.

  Fixed rather than `now()`, for a reason that is a correctness requirement and not tidiness. The
  list query's secondary sort is `created_at DESC` (`src/metabase/bookmarks/models/bookmark.clj:172-177`)
  and the whole fixture is built inside ONE transaction -- and on PostgreSQL `now()` is the
  transaction's start time, identical for every statement in it. Leaving the column to its default
  would therefore give every row the same value on that engine, making the secondary sort a tie whose
  resolution is the engine's business and not the query's. Two legs comparing tied rows would compare
  an arbitrary order. Distinct explicit values remove the tie, which is what makes AAP 0.10.2's
  \"row order\" an EXACT comparison rather than a hopeful one.

  2024 is inside MySQL's `timestamp` range (1970-2038), so the same literal works on all three
  engines. The value never reaches the wire: `normalize-bookmark-result` does not select `created_at`
  (`src/metabase/bookmarks/models/bookmark.clj:68-69`), so it decides order and nothing else."
  (OffsetDateTime/of 2024 1 1 12 0 0 0 ZoneOffset/UTC))

(defn- spec-value
  "Read `key` out of a fixture spec, which arrives from Kotlin as a `java.util.Map` with String keys."
  [spec key]
  (get spec key))

(defn- ->spec-kind
  "Validate the `\"kind\"` of one fixture spec, returning the canonical String."
  [spec index]
  (let [kind (spec-value spec "kind")]
    (when-not (and (string? kind) (contains? bookmark-models kind))
      (throw (ex-info (format "Fixture spec %d has kind %s. Valid kinds are %s."
                              index
                              (pr-str kind)
                              (pr-str (vec (sort (keys bookmark-models)))))
                      {:index index, :kind kind, :valid-kinds (set (keys bookmark-models))})))
    kind))

(defn- reject-inapplicable-spec-keys!
  "Fail loudly when a spec sets a projection its target kind does not have.

  `card_type` and `display` come from `report_card`, `authority_level` and `is_remote_synced` from
  `collection` (`src/metabase/bookmarks/models/bookmark.clj:131-151`). Silently ignoring one would
  produce a fixture that does not exercise the projection the test believes it is exercising -- the
  failure mode a differential harness is least able to notice, because both legs would agree on the
  wrong thing."
  [spec index kind]
  (doseq [[key kinds] {"card-type"       #{"card"}
                       "display"         #{"card"}
                       "authority-level" #{"collection"}
                       "remote-synced"   #{"collection"}}]
    (when (and (some? (spec-value spec key))
               (not (contains? kinds kind)))
      (throw (ex-info (format "Fixture spec %d sets %s, which only the %s kind has, but its kind is %s."
                              index
                              (pr-str key)
                              (pr-str (vec (sort kinds)))
                              (pr-str kind))
                      {:index index, :key key, :kind kind, :valid-kinds kinds})))))

(defn- ->created-at-offset
  "Validate one spec's `created-at-offset`, returning it as a long."
  [spec index]
  (let [offset (spec-value spec "created-at-offset")]
    (when-not (number? offset)
      (throw (ex-info (format (str "Fixture spec %d has created-at-offset %s. Every spec needs a "
                                   "distinct number of seconds, because the list query's secondary "
                                   "sort is created_at DESC and a tie has no defined resolution.")
                              index
                              (pr-str offset))
                      {:index index, :created-at-offset offset})))
    (long offset)))

(defn- ->ordering
  "Validate one spec's optional `ordering`, returning a long or nil."
  [spec index]
  (when-let [ordering (spec-value spec "ordering")]
    (when-not (number? ordering)
      (throw (ex-info (format "Fixture spec %d has ordering %s, which is neither a number nor absent."
                              index
                              (pr-str ordering))
                      {:index index, :ordering ordering})))
    (long ordering)))

(defn- item-attributes
  "The item row's attributes for one spec: the shared ones, plus whichever kind-specific projections
  the spec asks for.

  `:archived` is always set explicitly, including to `false`, so the fixture states what it means
  instead of relying on a column default -- the five archived predicates of
  `src/metabase/bookmarks/models/bookmark.clj:163-166` are exactly what an archived spec exists to
  exercise."
  [kind spec]
  (let [archived? (boolean (spec-value spec "archived"))]
    (merge
     {:name     (spec-value spec "name")
      :archived archived?}
     (when-let [description (spec-value spec "description")]
       {:description description})
     (case kind
       "card"       (merge (when-let [display (spec-value spec "display")]
                             {:display display})
                           (when-let [card-type (spec-value spec "card-type")]
                             {:type (keyword card-type)}))
       "collection" (merge (when-let [authority-level (spec-value spec "authority-level")]
                             {:authority_level authority-level})
                           (when (some? (spec-value spec "remote-synced"))
                             {:is_remote_synced (boolean (spec-value spec "remote-synced"))}))
       nil))))

(defn- do-with-fixture-item
  "Create one item row through toucan's own `with-temp` machinery and call `(f item-id)`.

  `do-with-temp*` is used rather than the `with-temp` macro because the number of items is a runtime
  value and a macro cannot take a spec list. Everything else about it is identical -- it merges
  `with-temp-defaults`, so `:creator_id`, `:database_id`, `:dataset_query`, `:entity_id` and a
  Document's ProseMirror body come from `test/metabase/test/util.clj:115-210` and cannot drift, and
  Metabase's own `:around` method runs (`test/metabase/test/redefs.clj:17-29`).

  It is also what DELETES the row. That is not a detail: `:rollback-only` does not work on this
  application database. Metabase replaces toucan's `do-with-transaction` for `java.sql.Connection`
  with a savepoint implementation that reads only `:nested-transaction-rule` from `options` and
  commits at depth 1 (`src/metabase/app_db/connection.clj:265-301`), so the option toucan would have
  passed to `next.jdbc` is silently dropped. What actually makes `with-temp` clean up is the
  `delete!` in its own `finally` (`toucan2/tools/with_temp.clj:64-68`) -- measured, not assumed: a
  `with-temp` Collection is gone afterwards while a hand-written `t2/with-transaction` with
  `{:rollback-only true}` leaves its row behind."
  [kind spec f]
  (t2.with-temp/do-with-temp* (get target-models kind)
                              (item-attributes kind spec)
                              (fn [item] (f (u/the-id item)))))

(defn- do-with-fixture-items
  "Create every item in `prepared`, each in its own nested `with-temp` scope, then call `(f built)`
  with the same entries carrying their `:item-id`.

  Recursive rather than iterative because each scope has to stay open around the callback: the items
  must all exist at once for the list query to join them, and each has to be deleted on the way out.
  The outermost scope is the one that opens the ambient transaction, and every inner one nests inside
  it, which is what lets the ported module join a single connection (AAP 0.7.2)."
  [prepared built f]
  (if-let [{:keys [kind spec] :as entry} (first prepared)]
    (do-with-fixture-item kind spec
                          (fn [item-id]
                            (do-with-fixture-items (rest prepared)
                                                   (conj built (assoc entry :item-id item-id))
                                                   f)))
    (f built)))

(defn- count-bookmarks
  "How many bookmark and ordering rows `user-id` owns right now, keyed by model.

  Read by [[do-with-bookmark-list-fixture]] on the way in and on the way out. On the way in it is a
  precondition: `GET /api/bookmark` is scoped by user and by nothing else
  (`src/metabase/bookmarks/api.clj:37-42`), so a row left behind by anything else would join the
  response and the comparison would be comparing test history. On the way out it is the proof that
  this fixture cleaned up after itself -- the failure that is otherwise invisible here and surfaces
  in some later test's assertion instead."
  [user-id]
  (into {:model/BookmarkOrdering (t2/count :model/BookmarkOrdering :user_id user-id)}
        (map (fn [[kind {:keys [model]}]]
               [kind (t2/count model :user_id user-id)]))
        bookmark-models))

(defn- delete-owned-bookmark-rows!
  "Delete every bookmark and ordering row belonging to `user-id`.

  Safe as a blanket delete because [[do-with-bookmark-list-fixture]] has already established that the
  user owned none when it started, so everything this removes is the fixture's own -- including any
  row a LEG wrote, which is the point: the ported module's `POST` insert and its ordering replacement
  have to disappear too, and only the ordering rows need this. The five bookmark tables would also be
  cleared by the cascade on their item foreign key when [[do-with-fixture-item]] deletes the item, but
  `bookmark_ordering` has no foreign key to anything -- it stores `type` and `item_id` as plain
  columns (`resources/migrations/initialization/metabase_postgres.sql:71-77`) -- so nothing would
  collect those. Deleting both is one rule instead of two and does not depend on that asymmetry."
  [user-id]
  (doseq [{:keys [model]} (vals bookmark-models)]
    (t2/delete! model :user_id user-id))
  (t2/delete! :model/BookmarkOrdering :user_id user-id)
  nil)

(defn- do-with-fixture-bookmarks
  "Insert one bookmark row per entry in `built`, plus an ordering row for each that asked for one, call
  `(f ctx)` with the context map [[do-with-bookmark-list-fixture]] documents, and delete every
  bookmark and ordering row the user owns on the way out.

  The bookmark rows are inserted directly rather than through `with-temp` because `created_at` has to
  be set explicitly -- `with-temp-defaults` would not, and the secondary sort is `created_at DESC`, so
  a fixture that let the database choose would have no deterministic expected order to assert
  (AAP 0.7.1). Cleanup is therefore this function's own responsibility, and the `finally` runs before
  the enclosing item scopes unwind, which is the order the item foreign keys require."
  [user-id built f]
  (try
    (let [items (mapv (fn [{:keys [kind spec offset ordering item-id]}]
                        (let [{:keys [model column]} (get bookmark-models kind)]
                          (t2/insert! model {:user_id    user-id
                                             column      item-id
                                             :created_at (.minusSeconds list-fixture-created-at-base
                                                                        offset)})
                          (when ordering
                            (t2/insert! :model/BookmarkOrdering {:user_id  user-id
                                                                 :type     kind
                                                                 :item_id  item-id
                                                                 :ordering ordering}))
                          {"kind"     kind
                           "name"     (spec-value spec "name")
                           "item-id"  item-id
                           "ordering" ordering
                           "archived" (boolean (spec-value spec "archived"))}))
                      built)]
      (f {"user-id" user-id
          "items"   items}))
    (finally
      (delete-owned-bookmark-rows! user-id))))

(defn do-with-bookmark-list-fixture
  "Build a `GET /api/bookmark` fixture for `user-kw` from `specs`, call `(f ctx)`, and return its value.
  Nothing survives the call, and that is checked rather than assumed: the counts of the bookmark rows
  this user owns are read on the way in and on the way out, a non-zero count on entry refuses to build
  the fixture at all, and a difference on exit throws with both maps.

  This is the golden dataset of AAP 0.7.1 as a parameter rather than as a fixed shape, because the
  differential harness needs several shapes: no rows at all, all five targets ordered, ordered and
  unordered rows interleaved, and optional projections both present and absent.

  `specs` is a list of maps with String keys -- a Kotlin `List<Map<String, Any?>>` reaches this
  unchanged. Order matters only in that `ctx` reports the items in the same order; the response order
  is the query's business, which is the point.

  | key                 | required | meaning                                                                        |
  |---------------------|----------|--------------------------------------------------------------------------------|
  | `\"kind\"`            | yes      | `\"card\"`, `\"dashboard\"`, `\"collection\"`, `\"document\"` or `\"exploration\"`       |
  | `\"name\"`            | yes      | the item's name, which reaches the wire as `name`                              |
  | `\"created-at-offset\"` | yes    | seconds subtracted from a fixed base to make the secondary sort deterministic  |
  | `\"ordering\"`        | no       | when present, a `bookmark_ordering` row with this `ordering` value              |
  | `\"description\"`     | no       | reaches the wire as `description`; absent means the key is dropped             |
  | `\"display\"`         | no       | `card` only                                                                    |
  | `\"card-type\"`       | no       | `card` only; the `report_card.type` the wire calls `card_type`                  |
  | `\"authority-level\"` | no       | `collection` only                                                              |
  | `\"remote-synced\"`   | no       | `collection` only; `is_remote_synced`                                          |
  | `\"archived\"`        | no       | archives the ITEM, which the list query must then exclude                      |

  A spec that sets a projection its kind does not have, an unknown kind, a non-numeric or duplicated
  `created-at-offset`, or a missing `name` throws with the diagnosis. A duplicated offset is rejected
  rather than tolerated for the reason [[list-fixture-created-at-base]] gives.

  `ctx` is a map with String keys:

  | key         | value                                                                                |
  |-------------|--------------------------------------------------------------------------------------|
  | `\"user-id\"` | the acting user's id -- the value the response's `user_id` must equal                |
  | `\"items\"`   | one map per spec, in spec order, each `{\"kind\" \"name\" \"item-id\" \"ordering\" \"archived\"}` |

  Every item is created in the Root Collection, and no permission is granted or removed. That is not
  an omission: `GET /api/bookmark` performs no per-item permission check at all -- it is user-scoped
  SQL (`src/metabase/bookmarks/api.clj:37-42`) -- so a fixture that granted anything would be
  describing a check that does not exist. The create path's permission behaviour is
  [[do-with-target-fixture]]'s job.

  Items are created through toucan's `with-temp` machinery and deleted by it; the bookmark and
  ordering rows are inserted directly, because `created_at` has to be explicit, and deleted by
  [[do-with-fixture-bookmarks]]'s own `finally`. **Cleanup is deletion, not rollback.** An earlier
  version of this function relied on `toucan2.connection/with-transaction` with `{:rollback-only true}`,
  copying the shape `with-temp`'s `:around` uses (`test/metabase/test/redefs.clj:26-29`), and that
  silently committed everything: Metabase replaces toucan's `do-with-transaction` for
  `java.sql.Connection` with its own savepoint implementation, which reads only
  `:nested-transaction-rule` from `options` and commits at depth 1
  (`src/metabase/app_db/connection.clj:265-301`), so `:rollback-only` never reaches `next.jdbc`. What
  makes `with-temp` clean is the `delete!` in its `finally` (`toucan2/tools/with_temp.clj:64-68`).

  The ambient transaction `with-temp` opens still matters for a different reason, and this function
  still runs inside it: `AppDbDataSource` joins `toucan2.connection/*current-connectable*` when it
  holds a live connection
  (`backend/clojure-compat/src/main/kotlin/metabase/compat/AppDbDataSource.kt:265-267`), so the ported
  module and the retained implementation read one connection and see the same rows. Both legs' own
  writes land there too, which is why the exit cleanup deletes by user rather than by remembered id."
  {:arglists '([user-kw specs f])}
  [user-kw specs f]
  (ensure-harness!)
  (let [username (->test-user-name user-kw)
        user-id  (test.users/user->id username)
        specs    (->vector specs)
        prepared (map-indexed
                  (fn [index spec]
                    (let [kind (->spec-kind spec index)]
                      (reject-inapplicable-spec-keys! spec index kind)
                      (when-not (string? (spec-value spec "name"))
                        (throw (ex-info (format "Fixture spec %d has name %s; a String is required."
                                                index
                                                (pr-str (spec-value spec "name")))
                                        {:index index, :name (spec-value spec "name")})))
                      {:kind     kind
                       :spec     spec
                       :offset   (->created-at-offset spec index)
                       :ordering (->ordering spec index)}))
                  specs)
        prepared (vec prepared)
        offsets  (map :offset prepared)]
    (when-not (apply distinct? (or (seq offsets) [::only-one]))
      (throw (ex-info (str "Two fixture specs share a created-at-offset. Each needs its own, so the "
                           "created_at DESC secondary sort has no tie for an engine to resolve as it "
                           "pleases.")
                      {:created-at-offsets (vec offsets)})))
    (let [before (count-bookmarks user-id)]
      (when-not (every? zero? (vals before))
        (throw (ex-info (format (str "%s already owns bookmark rows before this fixture created any, "
                                     "so `GET /api/bookmark` would return rows no fixture describes "
                                     "and the comparison would be comparing test history. Something "
                                     "earlier in this JVM did not clean up. Counts by model: %s.")
                                username
                                (pr-str before))
                        {:user-id user-id, :before before})))
      (let [result (do-with-fixture-items prepared []
                                          (fn [built] (do-with-fixture-bookmarks user-id built f)))
            after  (count-bookmarks user-id)]
        (when (not= before after)
          (throw (ex-info (format (str "The bookmark list fixture left rows behind. Every later "
                                       "`GET /api/bookmark` in this JVM would read them, because that "
                                       "query is scoped by user and by nothing else. Counts by model, "
                                       "before %s, after %s.")
                                  (pr-str before)
                                  (pr-str after))
                          {:user-id user-id, :before before, :after after})))
        result))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Model cleanup                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- ->model-entry
  "Coerce one entry of a model-cleanup list: a model on its own, or a `[model column]` pair."
  [entry]
  (if (or (string? entry) (keyword? entry))
    (->model-keyword entry)
    (mapv ->model-keyword (->vector entry))))

(defn do-with-model-cleanup
  "Run `f` (a no-argument callback) and afterwards delete every row of each model in `model-kws` that
  did not exist beforehand, returning `f`'s value. The Clojure equivalent of `mt/with-model-cleanup`,
  which is a macro.

  Use it when rows are created by something `with-temp` cannot wrap -- an endpoint call, or a
  repository write under test. `metabase.test.util/do-with-model-cleanup` captures each model's
  maximum id up front and, in a `finally`, raw-deletes everything above it and reindexes search, so
  the cleanup survives a throw from the callback.

  `model-kws` is a list of models, accepted in whatever form Kotlin finds convenient: a
  `java.util.List` (which is *not* `clojure.lang.Sequential`, hence the coercion), a Clojure vector, or
  a single value; and each element may be `\"model/BookmarkOrdering\"`, `\":model/BookmarkOrdering\"`,
  `:model/BookmarkOrdering`, or a `[model column]` pair such as `[\"model/QueryCache\" \"updated_at\"]`
  for a model whose new rows are identified by a timestamp rather than by id. Case and underscores are
  preserved, because model names are CamelCase and column names are snake_case.

  The underlying helper asserts the current test is not `^:parallel`, so the consuming JUnit test must
  not run this concurrently within one JVM. An empty list throws rather than silently cleaning nothing
  up."
  {:arglists '([model-kws f])}
  [model-kws f]
  (ensure-harness!)
  (let [models (mapv ->model-entry (->vector model-kws))]
    (when (empty? models)
      (throw (ex-info "do-with-model-cleanup needs at least one model; an empty list would clean nothing up."
                      {:model-kws model-kws})))
    (tu/do-with-model-cleanup models f)))
