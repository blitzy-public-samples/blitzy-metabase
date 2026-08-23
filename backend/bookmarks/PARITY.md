# `bookmarks` test-parity map

Assertion-level mapping from the retained Clojure test suite for the `bookmarks` module to the
Kotlin tests that replace it, for the Clojure → Kotlin fidelity pilot.

This document is the audit artifact for the **Test suite** gate of AAP §0.10.1 — *"100% of bookmarks
module's assertions ported, CI green"*. AAP §0.10.2 states the requirement precisely: *"All 36
assertions accounted for in `backend/bookmarks/PARITY.md` at assertion level … with every one
executable, not merely mapped."* The mapping exists so that the 100% figure is **auditable rather
than asserted** (AAP §0.9.1.2): every row below names the source assertion by file and line and the
Kotlin test method that must exercise it, so a reviewer can check the claim instead of believing it.

It is documentation only. It contributes nothing to the build, imports nothing and is imported by
nothing. Its whole value is in being complete, exact, and checkable against the two Clojure test
files it maps.

---

## 1. What this document does and does not claim

**Does.** It fixes the denominator (36 assertions), assigns every one of the 36 a destination test
class and a destination test method, states the arithmetic that reconciles the parts to the whole,
and records which new Kotlin tests are deliberately *outside* the 36 so the denominator cannot be
inflated by counting them.

**Does not.** It does not report a result. No line here says a gate has passed; a CI run says that.
It does not decide anything: where a judgement belongs to the user — the C-3 no-collateral-change
reading, the C-8 third boundary operation, the C-10 OpenAPI enum correction — this document
references AAP §0.9.3 and leaves the decision there.

---

## 2. The denominator

### 2.1 Assertions — the denominator is 36

Counted directly against the two files in this checkout, not inherited:

| File | Lines | `deftest` vars | `is` assertions | `mt/user-http-request` calls |
| --- | --- | --- | --- | --- |
| `test/metabase/bookmarks/api_test.clj` | 243 | **12** | **34** | **42** |
| `test/metabase/bookmarks/models/bookmark_test.clj` | 32 | **2** | **2** | 0 |
| **Total** | 275 | **14** | **36** | **42** |

Reproduce the count with:

```bash
for f in test/metabase/bookmarks/api_test.clj \
         test/metabase/bookmarks/models/bookmark_test.clj; do
  printf '%s: %s deftests, %s assertions, %s http calls\n' "$f" \
    "$(grep -c 'deftest' "$f")" \
    "$(grep -o '(is ' "$f" | wc -l)" \
    "$(grep -o 'user-http-request' "$f" | wc -l)"
done
```

If any of those numbers moves, the gate's denominator has moved with it and this document is stale:
**stop and reconcile the plan before editing a row**, because a mapping table that silently absorbs
a new assertion is exactly the failure it exists to prevent.

One near-miss worth naming, since it is the obvious way to arrive at 13 deftests. `bookmark-models`
at `api_test.clj:88-117` is a `defn` helper that seeds bookmark rows directly through Toucan — it is
not a `deftest` and contributes no assertion. It falls inside the line span between the deftest at
`:80` and the one at `:119`, so a range-based count attributes its lines to
`bookmark-card-type-tracks-current-card-type-test`; that deftest still has exactly 2 assertions.

### 2.2 HTTP round trips — 42, and never an assertion count

AAP §0.10.2: *"The two figures count different things and are kept apart deliberately: 34 is the
assertion denominator …, 42 is the number of HTTP round trips those assertions make."* The 42 calls
in `api_test.clj` break down as:

| Method and expected status | Calls | Where |
| --- | --- | --- |
| `:get 200` | 21 | `GET /api/bookmark` |
| `:post 200` | 9 | `POST /api/bookmark/{model}/{id}` |
| `:put 200` | 3 | **another module's endpoint** — `PUT card/:id` (`:58`), `PUT collection/:id` (`:75`, `:77`) |
| `:put 204` | 4 | `PUT /api/bookmark/ordering` (`:150`, `:159`, `:189`, `:228`) |
| `:delete 204` | 5 | `DELETE /api/bookmark/{model}/{id}` |
| **Total** | **42** | |

Two facts fall out of that table and both matter downstream.

1. **Every one of the 42 asserts a success status.** No call in the retained suite expects a 400, a
   403, a 404 or a 401. That is why §9 exists: the failure contracts of the endpoints are entirely
   unconstrained by the suite being ported, and porting the 36 does not establish them.
2. **The only calls that leave `/api/bookmark` are the three `:put 200`s.** `PUT card/:id` at `:58`
   and `PUT collection/:id` at `:75` and `:77` are the whole of the module's outbound traffic in
   this suite, and the three assertions that depend on them (`:59`, `:76`, `:78`) are exactly the
   three rows that must live outside `backend/bookmarks` (§7). Of the 42 calls, 40 act as `:rasta`
   and 2 as `:crowberto` (`:75`, `:77`, archiving and restoring the parent collection).

### 2.3 Both Clojure test files remain unmodified

`test/metabase/bookmarks/api_test.clj` and `test/metabase/bookmarks/models/bookmark_test.clj` are
**reference inputs, never write targets** (AAP §0.3.1). Neither is edited, moved, renamed or deleted
by this pilot, and neither appears in the ten-file allow-list of files that change outside the new
`backend/` tree. They keep their existing `:require` forms, so no import correction is needed on the
Clojure side. This is what lets them serve two roles at once: the source of the mapping below, and
the live baseline of the differential run described in §10.

---

## 3. Destinations and the naming contract

### 3.1 The four destination classes

| Destination class | Source root | Test task |
| --- | --- | --- |
| `metabase.bookmarks.BookmarkControllerTest` | `backend/bookmarks/src/test/kotlin/metabase/bookmarks/` | `:bookmarks:test` |
| `metabase.bookmarks.BookmarkResultNormalizerTest` | `backend/bookmarks/src/test/kotlin/metabase/bookmarks/` | `:bookmarks:test` |
| `metabase.verification.BookmarkCrossEndpointTest` | `backend/module-verification/src/test/kotlin/metabase/verification/` | `:module-verification:test` |
| `metabase.verification.BookmarksUnionQueryTest` | `backend/module-verification/src/test/kotlin/metabase/verification/` | `:module-verification:test` |

The class names are fixed by AAP §0.4.1 and §0.5.1, and the 31/3/1/1 distribution across them is
fixed by AAP §0.10.2. §7 explains why the split falls where it does.

### 3.2 The method column is normative

The **Test method** column is a requirement on the destination class, not a description of it. Each
named method must exist and must carry the assertion described in its row. The names are plain
camelCase JVM identifiers rather than Kotlin's backtick-quoted sentence form, for one reason: a
plain identifier is greppable, so every row in this document can be checked mechanically —

```bash
# Every method named in §4 and §5 must resolve to exactly one declaration.
grep -rn "fun postCollectionBookmarkReturnsCollectionId(" \
  backend/bookmarks/src/test/kotlin backend/module-verification/src/test/kotlin
```

A row pointing at a method that does not exist is worse than no row at all: it converts a gap in
coverage into a false claim of coverage. Where a destination class is generated after this document,
these names are the specification it is written to; where it already exists, a mismatch is a defect
in whichever of the two is wrong, and the fix is to make them agree — never to quietly drop the row.

Two further obligations, both from AAP §0.10.2's *"executable, not merely mapped"* wording:

- No row may be satisfied by a method annotated `@Disabled`, `@Ignore`, guarded by an
  `Assumptions.assume*` that is false in CI, or left as a body that asserts nothing.
- Both test tasks run with `failOnNoDiscoveredTests = true` (`backend/build.gradle.kts`), so a
  source set that compiles but discovers nothing is a build failure rather than a silent pass.

---

## 4. Mapping — `test/metabase/bookmarks/api_test.clj` (34 assertions)

Row numbers are stable identifiers for this document; `Line` is the line of the `is` form in the
file as it stands at the pilot's basis commit.

### `bookmarks-test` (`:11-51`) — 8 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 1 | `:18` | `POST bookmark/collection/{id}` → 200, and the response's `collection_id` equals the collection's id | `BookmarkControllerTest` | `postCollectionBookmarkReturnsCollectionId` |
| 2 | `:22` | `POST bookmark/card/{id}` → 200, and the response's `card_id` equals the card's id | `BookmarkControllerTest` | `postCardBookmarkReturnsCardId` |
| 3 | `:29` | `GET`: the card bookmark **contains the key** `display` | `BookmarkControllerTest` | `getCardBookmarkContainsDisplayKey` |
| 4 | `:31` | `GET`: the card bookmark **contains the key** `type` | `BookmarkControllerTest` | `getCardBookmarkContainsTypeKey` |
| 5 | `:33` | `POST bookmark/dashboard/{id}` → 200, and the response's `dashboard_id` equals the dashboard's id | `BookmarkControllerTest` | `postDashboardBookmarkReturnsDashboardId` |
| 6 | `:38` | `GET`: the set of `type` values is exactly `{card, collection, dashboard}` | `BookmarkControllerTest` | `getReturnsCardCollectionAndDashboardTypes` |
| 7 | `:42` | After `DELETE bookmark/card/{id}` (`:41`), the set of `type` values is exactly `{collection, dashboard}` | `BookmarkControllerTest` | `getOmitsCardAfterCardBookmarkDeleted` |
| 8 | `:48` | After deleting all three (`:41`, `:46`, `:47`), the set of `type` values is empty | `BookmarkControllerTest` | `getReturnsNoTypesAfterAllBookmarksDeleted` |

Notes on this deftest.

- **Rows 1, 2 and 5 are the create endpoint's contract.** They read `collection_id`, `card_id` and
  `dashboard_id` straight off the `POST` response, which is only possible because the endpoint
  returns the **raw inserted row** — `(first (t2/insert-returning-instances! …))`
  (`src/metabase/bookmarks/api.clj:58`) — and not a normalized `BookmarkResult`. The frontend
  requires the same thing independently: `createBookmark` builds a cache tag from `bookmark.id`
  (`frontend/src/metabase/api/bookmark.ts:30-35`), a key the normalized shape does not carry in that
  form. Any Kotlin implementation that returned the normalized DTO from `POST` fails rows 1, 2, 5,
  18 and 25 together, and breaks the frontend besides.
- **Rows 3 and 4 test key presence, not value.** They use `contains?`, which is where the
  normalizer's nil-dropping and an assertion meet head-on: `normalize-bookmark-result` removes every
  entry whose value is nil (`src/metabase/bookmarks/models/bookmark.clj:50`) and Jackson is
  configured `JsonInclude.NON_NULL` to reproduce exactly that. The fixture card in this deftest is
  created with `:display "area"` (`api_test.clj:15`), so `display` survives the drop and the key is
  present. A card with a null `display` would *lose* the key — correctly, and identically in both
  implementations — so the Kotlin test must keep the non-null fixture value rather than assume the
  key is unconditional.

### `bookmark-survives-card-dashboard-move-test` (`:53-60`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 9 | `:59` | **Cross-endpoint.** After `PUT card/{id} {dashboard_id …}` (`:58`), `GET` still contains a row whose `item_id` is the card's id | `BookmarkCrossEndpointTest` | `cardBookmarkSurvivesMoveToDashboard` |

### `bookmark-requires-only-read-perms-test` (`:62-68`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 10 | `:68` | `POST bookmark/card/{id}` → 200 (non-nil body) for a user with **read-only** collection access, under `mt/with-non-admin-groups-no-root-collection-perms` after `perms/grant-collection-read-permissions!` on `perms/all-users-group` (`:67`) | `BookmarkControllerTest` | `postCardBookmarkSucceedsWithCollectionReadOnlyPerms` |

This is the one assertion in the suite that constrains *which* permission the create path demands:
read, never write. It is the suite-side counterpart of the facade contract — `checkRead` is what the
create path calls, and `checkWrite` exists on `BoundaryFacade` without any endpoint calling it (AAP
§0.9.3 C-7). In `BookmarkControllerTest` the permission decision arrives from a substituted
`BoundaryFacade` returning `AccessResult.Allowed`, so what this row proves here is that the
controller demands the *read* arity and nothing stronger; that the retained permission machinery
answers the same way for the same principal is the separate 342-case facade parity matrix of AAP
§0.9.1.1, not this row.

### `bookmark-hidden-when-parent-collection-trashed-test` (`:70-78`) — 2 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 11 | `:76` | **Cross-endpoint.** `GET` is empty while the parent collection is archived by `:crowberto` via `PUT collection/{id} {archived true}` (`:75`) | `BookmarkCrossEndpointTest` | `getHidesBookmarkWhileParentCollectionTrashed` |
| 12 | `:78` | **Cross-endpoint.** `GET`'s `item_id` list is exactly `[card-id]` again after `PUT collection/{id} {archived false}` (`:77`) | `BookmarkCrossEndpointTest` | `getShowsBookmarkAgainAfterParentCollectionRestored` |

Rows 11 and 12 are the archived-predicate half of the list query seen from outside: the card itself
is never archived, so what hides and restores the bookmark is the trash operation's effect on the
card's `archived` column, filtered by the five ANDed `(archived = false OR archived IS NULL)`
predicates (`src/metabase/bookmarks/models/bookmark.clj:163-166`).

### `bookmark-card-type-tracks-current-card-type-test` (`:80-86`) — 2 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 13 | `:84` | `GET`: the first row's `card_type` is the string `"question"` | `BookmarkControllerTest` | `getCardTypeIsQuestionForNewCard` |
| 14 | `:86` | `GET`: `card_type` is the string `"model"` after `t2/update! :model/Card card-id {:type :model}` (`:85`) | `BookmarkControllerTest` | `getCardTypeBecomesModelWhenCardTypeChanges` |

Two notes, both about why these rows stay inside the module.

- **`:85` is a direct Toucan update, not another module's endpoint.** It mutates fixture state; it
  does not exercise `queries_rest`. That makes it a fixture concern rather than a cross-endpoint
  dependency, so rows 13 and 14 belong in `BookmarkControllerTest` and are *not* part of the three
  that leave (§7).
- **The wire value is a plain JSON string.** `card_type` is projected as the aliased column
  `report_card.card_type` over the physical `card.type`, the normalizer keywordizes it
  (`models/bookmark.clj:65-66`), and a Clojure keyword serializes to its name — so `"question"` and
  `"model"` are strings on the wire, never `":question"`. The Kotlin DTO must therefore carry a
  string (or an enum whose serialized form is the bare name), which is the kind of detail that
  produces a passing unit test and a broken client if it is guessed.

### `synced-collection-bookmark-test` (`:119-126`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 15 | `:123` | `GET`: the row named `"Synced"` has `is_remote_synced` **`true`** (strict `true?`, not merely truthy) | `BookmarkControllerTest` | `getReportsIsRemoteSyncedTrueForSyncedCollection` |

The fixture here is seeded by the `bookmark-models` helper (`:122`), not by the `POST` endpoint, and
`is_remote_synced` is a collection-owned projection — one of the columns that survive the normalizer
only for `type = "collection"` rows. The Kotlin assertion must be on the JSON boolean `true`, since
`is_remote_synced` is optional in the closed `BookmarkResult` shape
(`models/bookmark.clj:41`) and a nil would be dropped rather than serialized as `false`.

### `bookmarks-on-archived-items-test` (`:128-139`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 16 | `:136` | `GET`: the set of `type` values is empty when the bookmarked collection, card and dashboard are all archived | `BookmarkControllerTest` | `getOmitsBookmarksOfArchivedItems` |

### `bookmarks-ordering-test` (`:141-165`) — 4 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 17 | `:149` | `PUT bookmark/ordering` → 204 with a **nil** body | `BookmarkControllerTest` | `putOrderingReturns204WithNullBody` |
| 18 | `:154` | `GET` order is exactly `["dashboard", "card", "collection"]` | `BookmarkControllerTest` | `getHonoursOrderingDashboardCardCollection` |
| 19 | `:158` | `PUT bookmark/ordering` → 204 with a nil body on **re-order** | `BookmarkControllerTest` | `putReorderingReturns204WithNullBody` |
| 20 | `:163` | `GET` order is exactly `["card", "collection", "dashboard"]` after the re-order | `BookmarkControllerTest` | `getHonoursReorderingCardCollectionDashboard` |

**Rows 17 and 19 constrain the response body, not just the status.** `mt/user-http-request` returns
the parsed body, and both assert it is `nil`. The retained endpoint returns
`api/generic-204-no-content`, which is literally `{:status 204, :body nil}`
(`src/metabase/api/common.clj:310-312`). On the Kotlin side the equivalent is
`metabase.compat.HostResponse.body` being **null** — the type is `ByteArray?` precisely so that an
absent body is representable. An empty JSON object, an empty string or a zero-length array would
each break these two rows, and `{}` would additionally break the frontend's falsy-body guard
(`frontend/src/metabase/api/bookmark.ts:42-47`), which treats a returned body as a bookmark to build
a cache tag from.

Rows 18 and 20 are the ordering join and the `ORDER BY` seen from outside: three ordering rows
exist, so the dialect-dependent NULL-position difference (`models/bookmark.clj:172-177`) is not what
these two measure — that belongs to the golden-dataset comparison of AAP §0.7.1 (§8 below).

### `document-bookmarks-test` (`:167-193`) — 6 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 21 | `:172` | `POST bookmark/document/{id}` → 200, and the response's `document_id` equals the document's id | `BookmarkControllerTest` | `postDocumentBookmarkReturnsDocumentId` |
| 22 | `:178` | `GET`: a row with `type = "document"` is present | `BookmarkControllerTest` | `getIncludesDocumentBookmark` |
| 23 | `:179` | That row's `name` is `"Test Document"` | `BookmarkControllerTest` | `getDocumentBookmarkCarriesDocumentName` |
| 24 | `:180` | That row's `item_id` is the document's id | `BookmarkControllerTest` | `getDocumentBookmarkCarriesDocumentItemId` |
| 25 | `:183` | After `DELETE bookmark/document/{id}` (`:182`), no `"document"` rows remain | `BookmarkControllerTest` | `getOmitsDocumentAfterDocumentBookmarkDeleted` |
| 26 | `:192` | `GET` order is exactly `["document", "card"]` after ordering a document ahead of a card | `BookmarkControllerTest` | `getHonoursOrderingIncludingDocument` |

### `document-bookmarks-archived-test` (`:195-204`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 27 | `:203` | `GET`: no `"document"` rows for a bookmarked **archived** document | `BookmarkControllerTest` | `getOmitsBookmarkOfArchivedDocument` |

### `exploration-bookmarks-test` (`:206-232`) — 6 assertions

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 28 | `:211` | `POST bookmark/exploration/{id}` → 200, and the response's `exploration_id` equals the exploration's id | `BookmarkControllerTest` | `postExplorationBookmarkReturnsExplorationId` |
| 29 | `:217` | `GET`: a row with `type = "exploration"` is present | `BookmarkControllerTest` | `getIncludesExplorationBookmark` |
| 30 | `:218` | That row's `name` is `"Test Exploration"` | `BookmarkControllerTest` | `getExplorationBookmarkCarriesExplorationName` |
| 31 | `:219` | That row's `item_id` is the exploration's id | `BookmarkControllerTest` | `getExplorationBookmarkCarriesExplorationItemId` |
| 32 | `:222` | After `DELETE bookmark/exploration/{id}` (`:221`), no `"exploration"` rows remain | `BookmarkControllerTest` | `getOmitsExplorationAfterExplorationBookmarkDeleted` |
| 33 | `:231` | `GET` order is exactly `["exploration", "card"]` after ordering an exploration ahead of a card | `BookmarkControllerTest` | `getHonoursOrderingIncludingExploration` |

### `exploration-bookmarks-archived-test` (`:234-243`) — 1 assertion

| # | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- |
| 34 | `:242` | `GET`: no `"exploration"` rows for a bookmarked **archived** exploration | `BookmarkControllerTest` | `getOmitsBookmarkOfArchivedExploration` |

Rows 21-34 are the two bookmark types the request's stated scope does not mention. They are the
suite-side evidence for AAP §0.9.3 C-4: the runtime enum has five members
(`src/metabase/bookmarks/api.clj:14-17`) and twelve of the 34 API assertions exercise `document` and
`exploration` directly. Porting three types would fail these twelve rows before any contract
argument was reached.

---

## 5. Mapping — `test/metabase/bookmarks/models/bookmark_test.clj` (2 assertions)

| # | Deftest | Line | Asserts | Destination | Test method |
| --- | --- | --- | --- | --- | --- |
| 35 | `bookmarks-for-user-test` (`:7-9`) | `:9` | `bookmark/bookmarks-for-user` for `:rasta` returns a non-nil result — a live end-to-end execution of the five-branch union query | `BookmarksUnionQueryTest` | `unionQueryReturnsRowsForUser` |
| 36 | `normalize-bookmark-result-test` (`:11-32`) | `:27-32` | The 14-key joined row at `:13-26` normalizes to **exactly** the 5 keys `{item_id: 853, name: "Test Dashboard", type: "dashboard", description: "Dashboard description", id: "dashboard-853"}` | `BookmarkResultNormalizerTest` | `collectionPropertiesDoNotShadowDashboardProperties` |

Both are `^:parallel` deftests with no HTTP traffic, which is why the 42-call figure is entirely an
`api_test.clj` figure.

Row 36 is the densest single assertion in the suite and the Kotlin port must satisfy all of it at
once, with the **same** fixture row rather than a convenient subset:

- **Nil-dropping.** Six of the fourteen input keys have nil values (`report_card.archived`,
  `report_card.description`, `report_card.display`, `report_card.name`, `report_card.card_type`, and
  — after unqualification — nothing else); all six disappear.
- **Type-shadowing.** The row's `type` is `"dashboard"`, so `collection.description` and
  `collection.name` are dissoc'd before unqualification (`models/bookmark.clj:53-54`) and cannot
  shadow the dashboard's own `description` and `name`. That is the behaviour the deftest is named
  for.
- **Unqualification.** `report_dashboard.name` → `name`, `report_dashboard.description` →
  `description`, by taking the segment after the final `.` (`models/bookmark.clj:27-29`).
- **The compound id.** `id` is `"dashboard-853"` — `"<type>-<item_id>"` — and is a *string*, not the
  surrogate key of any bookmark row.
- **Two keys that must be gone.** `report_dashboard.archived` is `false`, which is non-nil and
  survives the nil-drop, yet `archived` is absent from the expected map: the final `select-keys`
  (`models/bookmark.clj:68-69`) is what removes it. And `created_at` — a real timestamp in the input
  — is dropped by the same `select-keys`.

That last point generalizes into a rule for the whole of §4: **`created_at` never appears in a `GET`
row.** The list query selects it and orders by it (secondary sort, `models/bookmark.clj:172-177`),
but the normalizer drops it, so no row in this document expects it and none should be added. The
only response in which `created_at` is visible is the raw inserted row returned by `POST` (§9).

---

## 6. Arithmetic

Per-deftest assertion counts for `api_test.clj`, in file order:

```text
bookmarks-test                                       8
bookmark-survives-card-dashboard-move-test           1
bookmark-requires-only-read-perms-test               1
bookmark-hidden-when-parent-collection-trashed-test  2
bookmark-card-type-tracks-current-card-type-test     2
synced-collection-bookmark-test                      1
bookmarks-on-archived-items-test                     1
bookmarks-ordering-test                              4
document-bookmarks-test                              6
document-bookmarks-archived-test                     1
exploration-bookmarks-test                           6
exploration-bookmarks-archived-test                  1

8 + 1 + 1 + 2 + 2 + 1 + 1 + 4 + 6 + 1 + 6 + 1 = 34
```

Reconciliation to the destinations:

| Class | Assertions | Which |
| --- | --- | --- |
| `BookmarkControllerTest` | **31** | 34 − 3 = the independent API assertions (rows 1-8, 10, 13-34 excluding the three below) |
| `BookmarkCrossEndpointTest` | **3** | rows 9, 11, 12 — `api_test.clj:59`, `:76`, `:78` |
| `BookmarkResultNormalizerTest` | **1** | row 36 — `bookmark_test.clj:27-32` |
| `BookmarksUnionQueryTest` | **1** | row 35 — `bookmark_test.clj:9` |
| **Total accounted for** | **36** | 31 + 3 + 1 + 1, matching the split stated in AAP §0.10.2 |

Row numbers 1-34 map to `api_test.clj` and 35-36 to `bookmark_test.clj`; every integer in 1-36
appears exactly once in §4 or §5.

---

## 7. Two test tasks, and why three rows leave this module

### 7.1 Why rows 9, 11 and 12 cannot live in `backend/bookmarks`

Those three assertions depend on a `PUT` to **another module's endpoint**: `PUT card/:id` at
`api_test.clj:58` (`queries_rest`) and `PUT collection/:id` at `:75` and `:77` (`collections`).
Neither endpoint is ported, neither is modifiable (AAP §0.9.2 MUST-NOT), and neither is reachable
from `backend/bookmarks`' test classpath — reaching them requires the composed Ring stack and the
retained-Clojure classpath. Their destination is therefore
`metabase.verification.BookmarkCrossEndpointTest` under `:module-verification:test`, which has both.

This is not a preference about where to put a test; it is the same boundary the pilot draws
everywhere else. A bookmark's visibility depends on state owned by another module (a card's
`dashboard_id`, a collection's `archived`), and the only honest way to assert that dependency is to
let the other module's real endpoint change the state. Restating what `PUT collection/:id` does — by
flipping `archived` with a direct update, say — would test a fixture rather than the integration,
and would keep passing after a change to the trash operation that genuinely broke bookmark
visibility.

### 7.2 The two test tasks

| | `:bookmarks:test` | `:module-verification:test` |
| --- | --- | --- |
| Rows from the 36 | 32 (31 controller + 1 normalizer) | 4 (3 cross-endpoint + 1 union query) |
| Classpath | the module's own output plus its Gradle-resolved dependencies | the retained-Clojure classpath (from `clojure -Spath -A:dev:test:ee:ee-dev`) **plus** `clojure-compat` **plus** the **shaded** module jar |
| Bookmarks main output | present — it is the code under test | **deliberately absent**, along with its unshaded dependencies |
| Class loading | everything parent-loaded by Gradle | the module resolves through the child-first `ModuleClassLoader`, exactly as in production |
| Database | none: no JDBC driver, no pool | live application database — H2, PostgreSQL and MySQL |
| Clojure | `org.clojure:clojure` absent from every configuration | present, with the Metabase `src` and `test` trees and the real test harness |

One filtered classpath cannot serve both, and the reason is worth stating rather than assuming. A
test in `backend/bookmarks/src/test` compiles against the module's own class files and resolves
Spring, Exposed and Jakarta Servlet from Gradle's parent-loaded configurations — so it exercises
neither the shaded artifact nor the child-first loader, and would pass while proving nothing about
what actually ships. AAP §0.9.1.2 puts it plainly: `:module-verification:test` is the only place
`RingEntryPoint`'s real job — discovering and child-loading a shaded artifact — is exercised, *"and
the absence of the module's own output is what makes the exercise real"*. That absence is enforced
by an executable gate (`verifyTestRuntimeClasspath` in
`backend/module-verification/build.gradle.kts`, wired into both `check` and `test`), because a
classpath assertion that is merely intended is a classpath assertion that drifts.

### 7.3 What `:bookmarks:test`'s classpath means for the 31 controller rows

`backend/bookmarks/build.gradle.kts` declares exactly two test dependencies —
`kotlin-test-junit5` and `spring-test` — and no JDBC driver, no connection pool and no Clojure. That
is deliberate, and it changes how the 31 rows are exercised there, so a reader should not be
surprised by it:

- Collaborators are **substituted through constructor injection**: a recording `BoundaryFacade`
  supplies identity, permission and content-validation answers, and the repositories are substituted
  so no SQL is issued. Constructor injection is used throughout the module for exactly this reason
  (AAP §0.4.5).
- Dispatch is nonetheless **real**: each row travels the production route through the Boot
  `DispatcherServlet` — handler mapping against the rewritten relative `pathInfo`, the message
  converters, the Jakarta validator and `@RestControllerAdvice` — rather than by calling a
  controller method directly. A silently unregistered exception resolver or a handler mapping
  written against the absolute path is the failure mode this module is most exposed to (AAP §0.4.4,
  §0.7.4), and a direct method call would hide both.
- Consequently `:bookmarks:test` proves **wire-shape and dispatch fidelity**, not database truth.
  The database-truth version of the same 34 API assertions is the differential run of §10, and the
  SQL's own fidelity is the golden-dataset comparison under `:module-verification:test`. All three
  are required; none substitutes for another.

---

## 8. Tests that carry no row, and must not be counted

Everything in this section is new work with no assertion in the retained Clojure suite behind it.
Naming these explicitly, and stating that they are outside the 36, is what keeps the denominator
honest — the gate is "100% of the module's assertions ported", not "as many Kotlin tests as
possible".

| Test | Task | Why it has no row |
| --- | --- | --- |
| `BookmarkServiceTest` | `:bookmarks:test` | Orchestration units — the create sequence's ordering (resolve target → `checkRead` → duplicate check → collection content check → insert and read back). No Clojure counterpart: the retained code expresses that order inline in `defendpoint` bodies and never unit-tests it. |
| `DialectTest` | `:bookmarks:test` | The three engine branches — the PostgreSQL `CAST(NULL AS integer)` pad, the MySQL `ORDER BY` direction, the `created_at` type mapping. No Clojure counterpart: `mdb/db-type` branches are covered only indirectly, by running the suite on each engine. |
| `ModulePackagingTest` | `:module-verification:test` | Keyed `ServiceLoader` discovery, child-loader isolation over two shaded provider jars, and thread-context-classloader behaviour at `init` and during dispatch. Entirely new infrastructure. |
| `BookmarksUnionQueryTest`'s golden-dataset methods | `:module-verification:test` | Row 35 is one `some?` assertion; AAP §0.7.1 extends the same class into a six-bookmark, five-archived-item fixture compared per engine. Everything beyond row 35 is new coverage, not a ported assertion. |
| `BoundaryFacadeParityTest`, `RingEntryPointTest`, `ModuleClassLoaderTest` | `:clojure-compat:test` | The facade allow/deny matrix, the entry-point ABI and scope guard, and the loader delegation table. They belong to `clojure-compat`, are counted by their own AAP gates (§0.9.1.1, §0.10.2), and are not part of this module's denominator. |

The same rule applies in the other direction: the failure contracts in §9 are additional obligations
on `BookmarkControllerTest`, and they are **not** rows in the 36 either.

---

## 9. Failure contracts — obligations the retained suite never states

**These are not rows in the 36.** They are additional obligations on `BookmarkControllerTest`,
recorded here because the 36 alone would leave them unmeasured, and kept out of the denominator so
the ported figure stays exactly 36.

The reason they are unmeasured is arithmetical, not editorial: all 42 round trips in the retained
suite assert a success status (§2.2). Nothing in it constrains any error path of the four endpoints.
Porting 36 success assertions therefore establishes 36 success behaviours and no error behaviour at
all — while `frontend/src/metabase/api/bookmark.ts` is a fixed consumer that sees both.

| Obligation | What must hold | Source of the contract |
| --- | --- | --- |
| Duplicate create | 400 whose message is exactly `Bookmark already exists`, for **all five** targets — the pre-insert existence check runs for every one, so `card`, `dashboard`, `collection`, `document` and `exploration` each have this behaviour | `src/metabase/bookmarks/api.clj:55-57` |
| Invalid `model` | 400 for any `model` outside the five-member enum, rejected before the handler body runs | `api.clj:50-52` (Malli `Models`, `api.clj:14-17`) |
| Invalid `id` | 400 for a non-positive or non-integer `id`, likewise rejected before the handler body | `api.clj:50-52` (`ms/PositiveInt`) |
| Missing target | 404, and **before** any permission decision — `read-check` runs `check-404` first | `src/metabase/api/common.clj:333-353`, surfaced as `AccessResult.NotFound` |
| Denied target | 403 when the target exists but is not readable | same, surfaced as `AccessResult.Denied` |
| Collection content validation | 400 carrying the **original `ex-message`** text, for `COLLECTION` targets only. The enterprise implementation throws `(ex-info error-message {:status-code 400})`, so the message is the exception message and `ex-data` carries only the status | `enterprise/backend/src/metabase_enterprise/library/validation.clj`, via `ContentCheck.Rejected` |
| Unauthenticated | whatever the retained stack returns for a caller with no session, unchanged — the `+auth` wrapper is not reimplemented, so this is asserted as a pass-through | the composed stack, captured |
| Unmatched path under the prefix | the module's own answer, **passed through** — not converted into a 403. `ScopeGuard` matches method and relative path against the operations the `ModuleHandler` publishes and applies the scope check only on a match | AAP §0.5.2 |
| Unmatched method on a known path | same pass-through requirement, for the same reason | AAP §0.5.2 |
| The `POST` row's shape | the complete top-level key set and the JSON type of every value — the surrogate `id`, `user_id`, the target's item-id column and `created_at`, and nothing else. Parity is on the whole key set, not merely on `id` being present | `api.clj:58`, and `bookmark.ts:30-35` as the consumer |
| Response headers | equality over a named allow-list: `Content-Type` plus any `Cache-Control` or `X-`prefixed header the retained stack sets. `Date`, `Content-Length`, `Server` and session cookies are excluded | the composed stack, captured |

### 9.1 The bodies come from captured baselines, not from judgement

**The error bodies for every row above are implemented from captured differential baselines, not
from a reading of what the errors ought to look like.** Spring's and Jakarta Validation's default
error shapes do not match Malli's by construction — different key names, different nesting,
different message text — so any body written from first principles would be a plausible invention
rather than the current contract. The procedure is: run the scenario against the retained
implementation, capture the exact status, body structure and allow-listed headers, and implement
`BookmarkExceptionHandler` to reproduce them.

That is the single most important sentence in this section. A reviewer who reads only one line of §9
should read that one.

### 9.2 How two runs are compared when both build their own fixtures

A mutating scenario cannot share one database state between the two legs — the first `POST` would
make the second a duplicate — so each scenario is a thunk executed twice, each execution inside its
own freshly created fixture. Generated keys therefore differ between the legs by construction, and
every field falls into exactly one of three treatments:

| Treatment | Fields | Method |
| --- | --- | --- |
| **Exact** | status code; the complete top-level key set, with no key added, dropped or renamed; the JSON type of every value; `type`, `model`, `name`, `description`, `display`, `card_type`, `authority_level`, `is_remote_synced`, `archived`; row order; and for errors `message`, the `errors` map and the `specific-errors` map | direct equality on parsed structures |
| **Relational** | `item_id`, `user_id`, and the `GET` row's compound `id` | each leg's value is asserted against **its own** fixture's entity id, and the compound `id` against `"<type>-" + item_id` of the same response. Cross-leg equality is never asserted, and no id is discarded |
| **Canonicalized** | the `POST` row's surrogate `id`; `created_at`; response headers | the surrogate `id` is replaced by a position-derived token after asserting it is a positive integer; headers are compared over the §9 allow-list; `created_at` as below |

`created_at` gets two steps rather than one, because reducing it to "parses, and falls in the
window" would let a different fractional precision or a `Z`-versus-offset rendering through. First
the retained implementation's **lexical** format is captured per engine and the Kotlin response is
asserted to match it in JSON type, fractional-second precision and zone representation; only then is
the instant itself normalized, since the two legs genuinely execute at two different moments. The
per-engine capture is required because the column is not the same type on every engine: zoned
`timestamp with time zone` on PostgreSQL and H2, naive `timestamp(6)` on MySQL (AAP §0.4.2).

Bodies are compared as parsed structures rather than as raw text, so JSON member order is not
asserted while the key set is.

---

## 10. Porting and verification are different things

AAP §0.9.1.2: *"Re-running the Clojure suite is verification, not porting. Both are required and
they answer different questions."* This document is the record of the porting half; it would be
incomplete without saying what the other half is, because a reader who sees only the mapping table
may reasonably conclude that a green `:bookmarks:test` settles the gate. It does not.

### 10.1 The differential run — does the new implementation agree with the old one?

All 34 API assertions in `test/metabase/bookmarks/api_test.clj` are executed through
`mt/user-http-request` **twice inside one CI job**: once against the Kotlin implementation, and once
with `-Dmb.bookmarks.impl=clojure`, which points the `"/bookmark"` route back at
`metabase.bookmarks.api`. Both legs run unmodified assertions against a live application database,
through the real session middleware and the real `+auth` wrapper.

What it answers: *do the two implementations behave the same way on the same inputs?* Nothing in the
Kotlin suite can answer that, because nothing in the Kotlin suite runs the Clojure implementation.

Two useful properties of running it as one job rather than two:

- **It doubles as the rollback verification.** The `-Dmb.bookmarks.impl=clojure` leg is the rollback
  switch (AAP §0.9.1.3) exercised on every build, so the retention claim is tested rather than
  assumed. Its 34 assertions passing is what shows the property still selects the retained handlers.
- **No principal and no state is handed between jobs.** Both legs execute on the calling thread
  under one set of Clojure bindings, so nothing is reconstructed from a user id (AAP §0.7.3), and
  each mutating scenario gets its own fixture per leg (§9.2).

### 10.2 The Kotlin suite — does the new code have the coverage?

The 36 rows of §4 and §5 give every assertion in the retained suite an **executable home inside the
new code**, so the behaviour is defended by tests that live with the implementation and fail on the
change that broke it, rather than only by a comparison that needs the old implementation to be
present. That is what makes the port maintainable after the pilot: the differential run is a
transitional instrument and the retained Clojure implementation is eventually removable; the Kotlin
suite is not.

Both are required. Neither is sufficient:

| | Differential run | Kotlin suite |
| --- | --- | --- |
| Question answered | do the two implementations agree? | does the new code have the coverage? |
| Runs the Clojure implementation | yes, as one of its two legs | no |
| Runs against a live database | yes | only under `:module-verification:test` |
| Survives removal of the retained code | no | yes |
| Localizes a failure to a unit | no — it reports a response-level difference | yes |

### 10.3 A mapped row is not a satisfied row

AAP §0.10.2 requires all 36 *"executable, not merely mapped"*. Concretely, a row in §4 or §5 is
satisfied only when its named method exists, is discovered by the JUnit Platform, executes in CI and
asserts what the row says it asserts. None of the following satisfies a row:

- a method annotated `@Disabled` or `@Ignore`, or excluded by a task-level filter;
- a method guarded by an assumption that is false in CI, so it reports as skipped;
- a method whose body is a comment, a TODO, or an assertion of something weaker than the row states;
- a method that exists only in a source set no task runs.

`failOnNoDiscoveredTests = true` catches the degenerate case of a whole source set discovering
nothing; the rest are caught by reading the test report against this table, which is what the table
is for.

---

## 11. How to audit this document

Four checks, in the order that finds problems fastest.

1. **The denominator still holds.** Run the loop in §2.1. Expect 12 / 34 / 42 and 2 / 2 / 0. Any
   other result means an assertion was added or removed in the retained suite, and this table must
   be reconciled before it is trusted.
2. **Every named method exists exactly once.** The last cell of every numbered row is a method name,
   so the whole column can be extracted and checked. Expect 36 names, and — once both Kotlin test
   source sets are in place — no output from the loop:

   ```bash
   awk -F'|' '/^\| *[0-9]+ *\|/ { gsub(/[ `]/, "", $(NF-1)); print $(NF-1) }' \
     backend/bookmarks/PARITY.md | sort -u | tee /tmp/parity-methods.txt | wc -l   # expect 36

   while read -r m; do
     n=$(grep -rho "fun $m(" backend/bookmarks/src/test/kotlin \
                             backend/module-verification/src/test/kotlin 2>/dev/null | wc -l)
     [ "$n" = "1" ] || printf 'CHECK %s -> %s declarations\n' "$m" "$n"
   done < /tmp/parity-methods.txt
   ```

   A method named here that does not exist is a false claim of coverage; a name that resolves twice
   is ambiguous. Either is a defect in this document or in the test source, and the fix is to make
   the two agree — never to delete the row.
3. **The counts are internally consistent.** 34 rows in §4 and 2 in §5; row numbers 1-36 each used
   once; the §6 column summing to 34; the destination reconciliation summing to 31 + 3 + 1 + 1 = 36;
   and the 12 / 34 / 42 and 2 / 2 figures identical wherever they appear.
4. **Every cited line resolves.** Each `Line` value should point at the `is` form described.
   Spot-check with, for example:

   ```bash
   sed -n '18p;59p;76p;78p;149p;192p;231p;242p' test/metabase/bookmarks/api_test.clj
   sed -n '9p;27p' test/metabase/bookmarks/models/bookmark_test.clj
   ```

**What this document is not evidence of.** It records the mapping; the CI run records the result. No
statement here should be read as a gate having passed, and the three user decisions that touch this
area — the no-collateral-change reading (C-3), the third boundary operation (C-8) and the OpenAPI
enum correction (C-10) — are recorded in AAP §0.9.3 with the default applied there, not decided
here.

**Rules.** `review_rules` reports that no user rules were provided, so no user-specified rule
governs this document and none is invented for it. What binds instead is AAP §0.10.1 and §0.10.2
(the Test-suite gate this file is the evidence for, and its "executable, not merely mapped"
wording), §0.9.1.2 (the denominator, the 31/3/1/1 split and the two-test-task rationale), §0.9.2
(the MUST-preserve list these assertions measure), and ordinary enterprise documentation practice.
