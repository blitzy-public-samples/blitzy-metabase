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
inflated by counting them. It also carries two things the mapping alone would leave unmeasured: the
failure contracts the retained suite never states (§9), and the accepted deviations — the places
where the ported implementation is knowingly not identical to the retained one (§10).

**Does not.** It does not report a result. No line here says a gate has passed; a CI run says that.
It does not decide anything: where a judgement belongs to the user — the C-3 no-collateral-change
reading, the C-8 third boundary operation, the C-10 OpenAPI enum correction — this document
references AAP §0.9.3 and leaves the decision there. §10 is disclosure on the same terms and not an
exception to it: it records every divergence found — three still accepted, five closed and kept as
records — and, for each, what closing it cost or would cost. The one that
cannot be closed inside the pilot at all is foreclosed by the AAP itself, which freezes the facade's
operations (§0.9.1.1, §0.9.2); reopening it needs an AAP amendment, and §10.2 names exactly which.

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
the live baseline of the differential run described in §11.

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
  The database-truth version of the same 34 API assertions is the differential run of §11, and the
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
| `BookmarkControllerTest`'s cascade-declaration case — `theElementCascadeIsDeclaredOnlyOnTheContainersTypeArgument` | `:bookmarks:test` | QA finding Issue 7. A structural assertion, not a behavioural one: it reflects over `ReorderRequest.orderings` and holds that the element cascade is declared exactly once, on the container's type argument, and never as a container-level `@field:Valid`. The behavioural cascade cases in §9 prove the cascade *fires* and cannot distinguish which declaration made it fire, which is how the deprecated pair survived. Its class does carry rows in §4; this one method does not. |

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
| Invalid `model` | **404, by declining** — not 400. `defendpoint` infers a clout route regex from the route-params schema, so the `model` segment is constrained to the five target kinds and a `model` outside them never matches the route; the handler calls `(respond nil)` and the host answers its own localized 404. The Malli refusal at `api.clj:50-52` is unreachable through the router. **The ported module reproduces the decline** — the operations `BookmarksModule` publishes hold `{model}` to the same five kinds, case-exactly, and compat's `ScopeGuard` reads the same pattern, so `bogus` and `CARD` are both declined and the host answers on both legs (§10.8, §10.9) | measured against `(api.macros/ns-handler 'metabase.bookmarks.api)`; regex inference at `src/metabase/api/macros.clj:179-205` via `src/metabase/api/common/internal.clj:34-64`; route compiled with it at `src/metabase/api/macros.clj:736-737`; decline at `:773-775` |
| Invalid `id` | the same, for the same reason: `ms/PositiveInt` carries its own `:api/regex` `[1-9]\d*`, so `0`, `-1`, `007`, `abc` and `%31` never match the route and the host answers **404**. **The ported module reproduces the decline**, holding `{id}` to that pattern on the raw segment (§10.8). What the pattern *admits* is part of the same contract: a digit string wider than `Long` matches the route on both legs and both then answer **400** with the identical validation envelope, measured | as above, plus `src/metabase/util/malli/schema.clj:138-146` for the `:api/regex`, and `src/metabase/api/macros.clj:742` for the decode-after-match order |
| Missing target | 404, and **before** any permission decision — `read-check` runs `check-404` first | `src/metabase/api/common.clj:333-353`, surfaced as `AccessResult.NotFound` |
| Denied target | 403 when the target exists but is not readable | same, surfaced as `AccessResult.Denied` |
| The `PUT /ordering` validation envelope | for every rejected body: 400, the two-key `errors` / `specific-errors` envelope, the nesting depth and array-versus-object shape at each level, the `errors` describe strings, and **the exact `specific-errors` message including its `, received: <value>` clause**. Three properties of that clause are contract, not detail: an absent key answers `missing required key` while a key sent as `null` answers the path's own wrong-value message; the received value is rendered as `pr-str` renders the value the CALLER SENT, so a number and a boolean are unquoted and a string is quoted; and an arbitrary-precision integer prints its digits with no `N` suffix. Fifteen bodies are compared leg against leg by equality (§9.3), and §10.3 to §10.5 record the seven that used to diverge | measured on both sides — the retained side through `metabase.api.macros/decode-and-validate-params` against the schemas at `src/metabase/bookmarks/api.clj:14-23` and `:84-85`, whose humanizer renders the value with `pr-str` (`src/metabase/util/malli.cljc:23-27`) |
| Collection content validation | 400 carrying the **original `ex-message`** text, for `COLLECTION` targets only. The enterprise implementation throws `(ex-info error-message {:status-code 400})`, so the message is the exception message and `ex-data` carries only the status | `enterprise/backend/src/metabase_enterprise/library/validation.clj`, via `ContentCheck.Rejected` |
| Unauthenticated | whatever the retained stack returns for a caller with no session, unchanged — the `+auth` wrapper is not reimplemented, so this is asserted as a pass-through | the composed stack, captured |
| Unmatched path under the prefix | the **host's** answer, reached by the module declining rather than replying. `ScopeGuard` passes an unmatched request through instead of converting it into a 403 — it matches method and relative path against the operations the `ModuleHandler` publishes and applies the scope check only on a match — and `BookmarksModule.handle` then returns no response, so `not-found-handler` produces the retained, localized 404. Detail in §10.6 | AAP §0.5.2; `src/metabase/api_routes/routes.clj:150-156` |
| Unmatched method on a known path | the same: declined by the module, answered by the host, and **never a 405** — the retained implementation has none, since an unmatched method reaches the same `(respond nil)` an unmatched path does | AAP §0.5.2; `src/metabase/api/macros.clj:773-775` |
| The request `Accept` header | **ignored for negotiation**, on all four operations. The retained response path never inspects it: `wrap-streamed-json-response*` serializes any collection body unconditionally, so a hostile or unsatisfiable `Accept` cannot change the status, the body or the `Content-Type`. A negotiating module would answer 406 *after* the handler returned, which on `POST` means a committed row and a failure to the caller | `src/metabase/server/middleware/json.clj:56-68`; reproduced by `config/WebConfig.configureContentNegotiation`, measured in §10.6 |
| The request `Content-Type` | a body is decoded **only** when the content type matches `^application/(.+?\+)?json`; any other value — an absent one included — leaves the endpoint with no body parameter, so the frozen schema answers the same 400 it answers for `{}`. Never a 415, which the retained stack has no path to produce for these routes | `src/metabase/server/middleware/json.clj:93-103`, and `src/metabase/api/macros.clj:607-612` for what the endpoint then sees; reproduced at the seam by `servlet/HostServletRequest`, measured in §10.6 |
| The `POST` row's shape | the complete top-level key set and the JSON type of every value — the surrogate `id`, `user_id`, the target's item-id column and `created_at`, and nothing else. Parity is on the whole key set, not merely on `id` being present | `api.clj:58`, and `bookmark.ts:30-35` as the consumer |
| An ordering replacement refused by an unstorable `item_id` | the **database end state**, not only the response: the caller is left with **no** `bookmark_ordering` row. `BookmarkOrderings` constrains each element's `item_id` with `ms/PositiveInt` — `pos-int?` — so every positive `Long` passes validation and an id wider than the 32-bit column reaches the write path. `save-ordering!` then issues `t2/delete!` and `t2/insert!` as two independent statements with no surrounding transaction, so the delete has **committed** by the time the insert fails in the driver. The ported implementation must therefore narrow `user_id` before the delete (whose own predicate needs it, and which the retained delete would equally fail on) and every `item_id` after it — before any `INSERT` is issued, so no wrapped 32-bit value can be stored. The response contract is unaffected: both legs answer the sanitized 500 envelope of §10.6. §10.13 records the measurement | `src/metabase/bookmarks/models/bookmark.clj:180-187` and `src/metabase/bookmarks/api.clj:19-23`, via AAP §0.7.2; asserted by `BookmarkConcurrentCreateTest.anOverWideOrderingItemIdStillCommitsTheDelete` |
| The `PUT /ordering` element cascade | a rejected ELEMENT is reported at `orderings[<index>].<member>` and **exactly once**, which requires the cascade into the container's elements to be declared exactly once. Jakarta Bean Validation defines that as `@Valid` on the container's **type argument**; the container-level form still cascades but is deprecated, and two declarations are two chances for the `specific-errors` map to carry a doubled entry. Kotlin emits type annotations into the bytecode only under `-Xemit-jvm-type-annotations`, so the declaration and the compiler argument are one obligation and are asserted together. §10.13 records the measurement | `src/metabase/bookmarks/api.clj:19-23` for the element schema; asserted behaviourally by `BookmarkControllerTest`'s indexed-path, wrong-type-table and fractional-`item_id` cases and structurally by `theElementCascadeIsDeclaredOnlyOnTheContainersTypeArgument` |
| Response headers | equality over a named allow-list: `Content-Type` plus any `Cache-Control` or `X-`prefixed header the retained stack sets. `Date`, `Content-Length`, `Server` and session cookies are excluded. The allow-list also admits `Accept`, so a response header no retained leg emits cannot appear on the ported one unnoticed — a negotiating Spring stack emits one on its 406 and 415. The null-bodied 204s are held to the same equality, and what that measured is in §10.6 | the composed stack, captured |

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
asserted to match it in JSON type, date and time-of-day width, separator, fractional-second
*precision class* and zone representation; only then is the instant itself normalized, since the two
legs genuinely execute at two different moments. The class rather than the digit count, because the
serializer suppresses trailing zeros: the same `timestamp(6)` column rendered `…45.61191Z` on one leg
and `…45.694269Z` on the other, five digits against six, for two values of identical precision. The
three classes are `whole-second`, `sub-second<=micro` and `sub-second>micro`, which is what
distinguishes a genuine precision change — a column that started truncating to milliseconds, or one
side dropping the fraction — from arithmetic. The
per-engine capture is required because the column is not the same type on every engine: zoned
`timestamp with time zone` on PostgreSQL and H2, naive `timestamp(6)` on MySQL (AAP §0.4.2).

Bodies are compared as parsed structures rather than as raw text, so JSON member order is not
asserted while the key set is.

### 9.3 The instrument: `BookmarkDifferentialResponseTest`

§9 and §9.2 describe obligations and a method. This section names the executable that applies them,
because a method nothing runs is a paragraph.

`backend/module-verification/src/test/kotlin/metabase/verification/BookmarkDifferentialResponseTest.kt`
— **183 JUnit cases**, in `:module-verification:test`. It is hosted there and not in `:bookmarks:test`
for the reason that module exists: its test runtime classpath is the retained-Clojure classpath plus
`clojure-compat` plus the **shaded** module jar, and deliberately not the bookmarks main output. That
is the only classpath on which the retained implementation and the artifact the pilot actually ships
can be driven side by side in one JVM. It is a path AAP §0.5.1's 66-file enumeration does not name;
§0.10.2 and §0.10.3 mandate the harness and name no file for it.

**Two stacks, composed identically, one leaf apart.** Each leg is built by
`test/metabase/server/test_handler.clj:9-13`'s own construction over a one-entry route map:
`make-handler` over `make-routes` over `(handlers/routes (route-map-handler {"/bookmark" leaf})
not-found-handler)`. Composing the real thing rather than hand-picking middleware is what makes the
comparison mean anything, and it settles the middleware question by not asking it: both legs get the
host's whole onion — session resolution and `bind-current-user`, `+auth`, `wrap-json-body` and
`wrap-streamed-json-response`, `catch-api-exceptions` and `catch-uncaught-exceptions`, the security
headers, the fallback content type — in production order and one construction. The leaf is the only
difference:

| Leg | Leaf | Why that is the right leaf |
| --- | --- | --- |
| retained | `(metabase.api.macros/ns-handler 'metabase.bookmarks.api)` | precisely what `src/metabase/api_routes/routes.clj:158-160` applies to the symbol at `:187` when `-Dmb.bookmarks.impl=clojure` selects Clojure, so this is the retained implementation as the router mounts it — `defendpoint`'s own middleware included, which is where the automatic OAuth scope check lives |
| ported | `metabase.compat.RingEntryPoint.ringHandler("/bookmark")` | precisely what `:188` mounts otherwise |

`wrap-json-body` is the wrapper whose absence caused the defects this harness was built to catch. In
production it decodes the request body and installs a `clojure.lang.PersistentArrayMap` as `:body`;
every earlier Kotlin test hand-composed a `ByteArrayInputStream`, a shape the host never produces, so
`PUT /ordering` was never exercised as it is actually called. Because the real route map is composed,
`:path-info` is also rewritten by the host (`src/metabase/api/util/handlers.clj:18-25`) rather than
fabricated: requests carry client-facing URIs such as `/api/bookmark/card/42`.

**A transparent probe inside `+auth`** records what the leaf did, which the outer boundary conflates.
It changes nothing — request passed through untouched, the host's own `respond` and `raise` invoked
with exactly what the leaf produced, a throw recorded and re-thrown — and it lets three outcomes be
told apart: the leaf answered; the leaf **declined** with `(respond nil)` and the host answered; the
leaf was never reached because `+auth` refused. That distinction is the assertion in the
unauthenticated and fall-through cases, and it is what §10.8 rests on. A throw is recorded as well as
re-thrown because the two legs refuse differently — the retained handler throws `ex-info`
synchronously and `catch-uncaught-exceptions` converts it, while `RingTypes.dispatch` calls `raise` —
and recording only `respond` would have made the retained leg look unreached on every 400, 403 and
404.

**Coverage, by group.** Every case is named, and a failure names the field that diverged.

| Group | Cases | What they cover |
| --- | --- | --- |
| `GET /api/bookmark` | 10 | empty; all five targets fully ordered; ordered and unordered rows interleaved (asserted as an engine-neutral subsequence, ascending `ordering` then descending `created_at`); optional projections present and absent; archived items of every type excluded; no session; and the four `Accept` values of §10.6's negotiation row |
| `POST /{model}/{id}` | 35 | success and duplicate for all five targets; absent target (404) and denied target (403) for all five; the eight route-parameter paths of §10.8, which **both** legs must decline; the two ids the route pattern admits and no row holds (§10.8, 400 and 404); no session; and the same four `Accept` values, the `POST` case additionally asserting per leg which rows the caller ends up owning, because a 406 raised *after* the handler returns leaves the row committed |
| `DELETE /{model}/{id}` | 27 | an existing bookmark for all five targets, each with a follow-up `GET`; a non-existent one for all five (204 either way, no permission check on this path — AAP §0.9.3 C-7); the same eight route-parameter declines and the same two admitted ids (400 and 204); no session; the four `Accept` values; and two of the four 204 `Content-Type` rows of §10.6 |
| `PUT /ordering` | 63 | a valid ordering and a replacement, each followed by a `GET` that asserts the order just written; **eighteen** validation and coercion bodies, every one now asserted as full-response **equality** — the seven `PUT`-body rows §10.6 tabulates as measured-identical (its six-row table plus the closed `item_id: 1.5` row), the ten §10.3 to §10.5 closed on 2026-08-26, and an empty `orderings` array; the **nineteen** top-level non-object bodies of §10.15 and §10.16, added 2026-08-28 for QA Issue 1 and also asserted as equality — seventeen that diverged before it and the two, JSON `null` and JSON `false`, that must **not** change and are the controls for it, the four top-level JSON **strings** among them having moved here from a pinned factory once the seam fix of §10.16 closed them; the divergences of §10.11 and §10.14, pinned to the bodies each side is measured as producing, §10.14 having gained its root row from the same finding; the sixteen request-media-type rows of §10.6 (six refused bodiless, six refused carrying a body, four admitted); the four `Accept` values; two of the four 204 `Content-Type` rows; and no session |
| Fall-through | 8 | an unknown sub-path, an over-long path, `GET` on `/ordering`, `PUT` on a target, `PATCH`, `HEAD`, `TRACE` and the host-intercepted `OPTIONS`. Both legs must **decline** so the host's `not-found-handler` answers: no Kotlin-invented 404, no 405, and no `TRACE` echo |
| Scope enforcement | 5 | a restricted-scope token on a route parameter the regex refuses, on `POST` and on `DELETE` — the two rows §10.9 records, now **identical on both legs** because the guard reads the patterns the module publishes; plus the three rows that bounded them, also identical: a matched operation refused for scope on both, a path outside the guard's grammar declined on both, and the `::unrestricted` sentinel every session and unscoped JWT carries passing both through |
| `PUT /ordering` — JSON nesting depth | 5 | added 2026-08-27 for QA P5-2: an ignored field nested 499, 500 and 999 deep, 999 deep beside an invalid entry, and one body past the host's own ceiling, which must escape **both** legs as the same `StreamConstraintsException` with neither leaf entered. 500 and 999 are the two the module answered 400 and a sanitized 500 on before the fix |
| `PUT /ordering` — accepted integral `item_id` forms | 7 | added 2026-08-27 for QA P5-1: `1e3`, `1E3`, `1e+3`, `1000.0`, `1.0`, `0.0000001e7` and `1.00000000000000001`. Each asserts the response **and** the `bookmark_ordering` row each leg stored, read back inside that leg's own fixture, because a 204 that stored a different id would otherwise pass |
| Content-Security-Policy | 7 | added 2026-08-27 for QA P6-1: the four module-reported 4xx (absent target 404, denied target 403, and two 400s), where the retained policy carries **no** style nonce because `api-exception-response` sets the zero-arg security headers and the response's copy wins the outer merge; and the three that must keep their nonce — the 200 list, the 204 empty ordering, and the host's 404 for an unmatched path |

**Two properties that make it non-vacuous, both established by deliberate perturbation rather than by
inspection.** Every ordinary case asserts the retained status against an expected value as well as
comparing the two legs, so two identical 500s cannot pass as parity; and each ordering scenario
asserts that the order it requests differs both from the fixture's natural `created_at` order and from
the other scenario's, because an expected order that coincides with the natural one would assert
nothing. Perturbing one expected status, one canonicalized field and one request body each produced a
single named failure identifying the case and the field.

**The route-parameter and scope cases were shown non-vacuous the same way, by reintroducing each
defect rather than by editing an expectation.** Both perturbations were made in production code, run,
and reverted to a byte-identical file (`sha256sum` before and after), and each failed only the cases
its own rule owns:

- Dropping the patterns from the strings `BookmarksModule.OPERATIONS` publishes — writing
  `"/{model}/{id}"` where the module publishes
  `"/{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}"`, which restores exactly
  the coarse ownership test §10.8 describes — failed **17** of the differential cases, which the class
  then numbered 88, and only
  those: the 14 route-parameter declines (`POST` and `DELETE` times the seven paths), the two
  restricted-token rows, and the `::unrestricted` row, each naming itself and the body the ported leg
  answered instead. The over-long path still passed, which is what shows the segment-count rule and
  the pattern rule are independent rather than one standing in for both. It also failed
  `BookmarkControllerTest`'s two operation assertions and four cases in `ModulePackagingTest`,
  including section 4.6's exact published-operations check against the shaded artifact — so the same
  regression is caught in three places, on three classpaths.
- Making `ScopeGuard` ignore a published pattern — the guard-side half, with the module left correct —
  failed **exactly the two** restricted-token rows here and **ten** cases in
  `clojure-compat`'s `RingEntryPointTest`, and nothing else: the module still declined, so the 14
  declines stayed green. That is the measurement that shows the two rows are the guard's and not the
  module's, and it reproduced §10.9's historical 403 body verbatim.

**One fixture per leg, per scenario, and nothing committed.** A mutating scenario cannot share
database state — the first leg's `POST` would make the second a duplicate — so each scenario is a
thunk run twice, each run inside a fixture built by `test_bridge.clj`. Items come from toucan's
`with-temp` machinery and are deleted by it; bookmark and ordering rows are inserted directly, because
`created_at` must be explicit for the secondary sort to have a deterministic expected order, and are
deleted on the way out. **Cleanup is deletion, not rollback:** Metabase replaces toucan's
`do-with-transaction` for `java.sql.Connection` with a savepoint implementation that reads only
`:nested-transaction-rule` and commits at depth 1 (`src/metabase/app_db/connection.clj:265-301`), so
`{:rollback-only true}` never reaches `next.jdbc` and a fixture that relied on it committed everything
it wrote. Both the bridge and the harness now read the acting user's owned-row counts on the way in and
on the way out: a non-zero count on entry refuses to build the fixture, and any difference on exit
fails the case that caused it rather than some later test that merely read it.

The ambient transaction still matters for a different reason and both legs still run inside it:
`AppDbDataSource` joins `toucan2.connection/*current-connectable*` when it holds a live connection, so
the module and the retained implementation read one connection and see the same rows.

**What it does not cover.** The schema half of the parity gate — `generate-openapi` and
`lint-openapi` are separate and are not run from here. Engines other than the one the run selects:
nothing in the assertions assumes H2, and CI runs this task on all three, but a single local run
measures one. And the retained Clojure suite itself, which is the separate differential leg described
in §11.

---

## 10. Accepted deviations from retained behaviour

**These are not rows in the 36 either, and they are not obligations like §9's — they are the places
where the Kotlin implementation is knowingly *not* identical to the retained one.** **Six** remain
after this checkpoint: five on the wire — §10.2, four English strings where the retained stack
localizes; §10.11, a form-encoded `PUT /ordering` body; §10.12, the lost duplicate-create race, which
is a deliberate correction *towards* the AAP's stated contract and away from what the retained leg
does; §10.14, a non-finite numeric `item_id`, which was *found* at the 2026-08-27 checkpoint while QA
P5-1 was being closed rather than closed with it; and §10.17, an ordering list of 16,384 or more
distinct orderings, which is a second deliberate correction away from a retained failure — and one
not on the wire, §10.7.
**No entry in this section is open.** Every one of the six is a divergence that was measured, weighed
and ACCEPTED, and each says on its own face why closing it would cost more than it buys; none is
waiting on work.

**This section has made that claim before and been wrong, so it says what changed rather than merely
repeating it.** The 2026-08-27 text read
*"Five remain … and none is open"* while a top-level non-object `PUT /ordering` body was answering a
materially different 400 envelope on the two legs — the divergence QA raised as Issue 1 (MEDIUM,
blocking) on 2026-08-28. It was not recorded because nothing had measured it: the differential suite's
`PUT /ordering` body table carried wrong-type bodies *inside* the envelope and none whose top level was
not an object, and `web/dto/ReorderRequest`'s own documented table asserted the right answer for `[]`
that the implementation never produced. §10.15 closed the fourteen shapes the module owned and, in
doing so, found four it did not — the top-level JSON **strings**, whose cause was in
`backend/clojure-compat`'s Ring conversion rather than in this module — and recorded them here as the
one genuinely OPEN entry this section has ever carried, §10.16. Both halves are now closed and both
are kept as closed records. The miss is stated because a record that quietly acquires the entry it
should have had is worth less than one that says where its coverage ended.

**Eight** entries are kept as closed records rather than deleted, which is this section's convention —
§10.3, §10.4, §10.5, §10.8, §10.9, §10.13, §10.15 and §10.16, every heading in this section that reads
CLOSED. Each is kept for its own reason: §10.3, §10.4 and §10.5, closed on 2026-08-26 by QA finding
F4-3 and now asserted as full-response
equality (the reader who finds the old messages in `git log`, in a source comment, or in a stale
review note needs to see that they were measured, fixed and re-measured rather than quietly
reinterpreted); §10.8, because the retained behaviour it documents is counter-intuitive and because
§9 and §10.6 previously described it wrongly; §10.9, because the fix that closed it changed a
published, compat-owned grammar, and a later module author publishing an operation needs the reason it
has the shape it has; §10.13, because it closed two findings at once — QA Issues 6 and 7 — and because
the cascade it de-duplicated is declared in a place a later reader will not think to check; §10.15,
because the shape it closed is the one shape of the validation body
whose `specific-errors` value is not a map, and because two of its inputs — JSON `null` and JSON
`false` — must **not** take that shape for a reason no Kotlin reader will rediscover; and §10.16,
because it is the only entry whose fix is in `backend/clojure-compat` rather than in this module, and
because the arm it changed is the seam's one media-type-dependent decision — a reader who deletes that
discrimination reintroduces QA Issue 1 for four bodies and changes the raw-entity affordance for
everything else.

The count read *"Six"* here until 2026-08-28 and named six of the seven CLOSED headings that then
existed, omitting §10.13. It is stated as the number of CLOSED headings rather than as a prose list so
the two cannot drift again: **six live entries above, eight closed records, and no open entry.**

**The letters are stable identifiers, not a sequence.** A closed entry keeps the letter it was
recorded under, so the live ones read A (§10.2), E (§10.7), F (§10.11), G (§10.12), H (§10.14) and
J (§10.17), with B, C and D retired to §10.3, §10.4 and §10.5 and **I** retired to §10.16 the same
way. Renumbering would break every citation in the Kotlin sources and in the review
notes that point at them, which is the opposite of what a record is for. **§10.10 is deliberately
unused** for the same reason: the number `10.11` was already cited by
`BookmarkDifferentialResponseTest` — in five places, one of them a test display name — before the
section was written, and a gap costs a reader one sentence where churning five citations costs a
re-run of the evidence. §10.15 carries no letter because it is closed and was never live, and no
letter is issued after J: the next live deviation takes K rather than reusing I.

Each is recorded here because AAP §0.2.4 freezes the wire format, so a divergence that is neither fixed nor written down is
a silent redesign; and because the resolution the code review offered for the localization item was
explicitly *"or record the divergence as an accepted deviation in `PARITY.md` with the locale-pin
caveat stated"*.

Nothing in this section is inferred from the code. **Both** implementations were measured, by the
method in §10.1, so every value below is an observation on each side rather than a reading of what
either ought to produce. That is also why §10.6 exists and is as long as it is: the same measurements
showed nine further validation cases identical, one item that a source comment previously listed as a
limitation already closed, the ten bodies §10.3 to §10.5 once diverged on now identical, and three
whole classes of wire behaviour — `Accept` negotiation, request media type and the null-bodied 204's
`Content-Type` — identical after measurement. Recording only the divergences would have made this a
selective disclosure. §10.7 is the one entry the §10.1 method did not produce, because it is not a response
body; its evidence is a differential row count and is named there. §10.8, §10.9 and §10.11 were
produced by the §9.3 harness instead, which measures the composed request path rather than the
validator, and that is precisely why they say something §10.1's method could not: §10.6's last three
rows are true of the two validators and were false of the two request paths.

**One consequence of the closures worth stating once.** §10.1's instrument reads a validator and a
module in isolation, and three of its findings — §10.3, §10.4 and §10.5 — were closed by changes that
are only measurable at the request level, because what closed them is the *original request document*
being carried to the error translator. The values in those closed tables are therefore the §10.1
measurement as it stood, and the proof that they are now identical is §9.3's, on whole responses
through two composed host stacks. Where the two instruments disagreed, the harness won: §10.5's
`BigInt` row is the recorded instance.

**The "after" column of §10.3 to §10.5 was measured by the §9.3 harness too, not by §10.1's
instrument.** Each of the fifteen `PUT /ordering` bodies was dispatched through both composed stacks
and both parsed bodies were printed and read side by side, then the pinned expectations were deleted
and the cases left to the harness's ordinary equality comparison — which compares the status, the
complete key set, the JSON type of every value, the `errors` map and the `specific-errors` map alike.
So "identical" here means two observed bodies that were equal, and it stays true only while that
factory passes.

### 10.1 How each one was measured

Both sides were measured. Neither column of the tables below is a reading of what an implementation
*ought* to produce.

**The Kotlin side, through the production dispatch route.** A throwaway JUnit test was added under
`backend/bookmarks/src/test/kotlin/metabase/bookmarks/`, run once, and deleted. It constructs
`BookmarksModule`, calls `init(HostServices(facade, dataSource))`, then `handle(HostRequest(...))`
for each body — the same path `BookmarkControllerTest` drives and the same path a real request
takes: `ModuleHandler.handle` → operation match → `HostServletRequest`/`HostServletResponse` →
`DispatcherServlet` → `@RestControllerAdvice`. So each Kotlin body below is what a client receives,
not what a unit-level translation function returns in isolation. Two properties of that harness
decide what it can show:

- The `DataSource` it was given raises `UnsupportedOperationException` on `getConnection`, which
  makes the measurement self-checking in both directions: a rejected case produces a 400 body, and an
  *accepted* case is unmistakable because it reaches the database and the stub raises. §10.6's
  accepted rows were established that way, not by reading the DTO.
- It measures the module in isolation from the host's request middleware. That is the right scope for
  a body `BookmarkExceptionHandler` produces, and the wrong scope for anything the host answers
  before dispatch — §10.6's last two rows are host behaviour and are cited to the retained source
  instead.

**The retained side, through the retained validator.** The same inputs were put through
`metabase.api.macros/decode-and-validate-params` — the function `defendpoint` itself expands to
(`src/metabase/api/macros.clj:400-426`) — against the retained schemas taken from
`metabase.bookmarks.api` rather than restated (`Models` and `BookmarkOrderings`,
`src/metabase/bookmarks/api.clj:14-23`, and the `:put "/ordering"` body schema at `:84-85`). Its
`ex-data` carries the `:specific-errors` and `:errors` maps verbatim, and
`src/metabase/server/middleware/exceptions.clj:43-44` returns exactly those two as the response body
whenever `:errors` is present, so what was read is what a client receives.

**What this measurement is and is not.** It is a differential comparison of the *validation
envelope*, and every claim in §10.2 through §10.6 rests on it. It is **not** the full-response
differential harness of AAP §0.10.2, which compares whole responses across two identically composed
stacks. That harness now exists — `BookmarkDifferentialResponseTest`, §9.3 — and it is a different
instrument at a different scope: this one reads a validator and a module in isolation, that one
drives two complete host stacks. Reading this section as evidence that the whole gate is met would
still be wrong, and the difference is not academic: §9.3's first run overturned two rows of §9 and
one row of §10.5, and found §10.8.

To reproduce the Kotlin half: dispatch the body through `BookmarksModule.handle` as above and read
`HostResponse.body` as UTF-8. To reproduce the retained half: call
`(metabase.api.macros/decode-and-validate-params :body [:map [:orderings metabase.bookmarks.api/BookmarkOrderings]] params)`
and read `(select-keys (ex-data e) [:specific-errors :errors])`. Every quoted value is a complete
`specific-errors` map or the one message inside it, as the column heading says.

### 10.2 Deviation A — four English strings where the retained stack localizes

| Kotlin constant | Retained value | Retained localization mechanism |
| --- | --- | --- |
| `TARGET_NOT_FOUND_BODY` — `Not found.` | `src/metabase/api/common.clj:264-265` | `deferred-tru` |
| `PERMISSION_DENIED_BODY` — `You don't have permissions to do that.` | `src/metabase/api/common.clj:282-283`, and `:296` for the `throw-403` form | `tru` |
| `BookmarkValidationErrors.RECEIVED_CLAUSE` — the word *received* inside `, received: ` | `src/metabase/util/malli.cljc:27` | `(i18n/tru "received")` — the word itself is translated, inside a message that otherwise is not |
| `BookmarkValidationErrors.DESCRIBE_POSITIVE_INT` — `value must be an integer greater than zero.` | `src/metabase/util/malli/schema.clj:140` | `deferred-tru` |

The fourth row is beyond the three the review named; it is included because the same measurement
found it and omitting it would make this table a partial disclosure.

**Why it is accepted rather than fixed.** Translation is not reachable from inside the module. The
module's entire permitted surface is the eight allow-listed `metabase.compat` SPI types (AAP §0.2.4),
and the facade's operations are frozen by AAP §0.9.1.1 and §0.9.2 at exactly `currentUserId`,
`checkRead`, `checkWrite` and `checkAllowedContent` — the request's own *"exposing exactly"* wording.
Adding a fifth, translation operation would be a further deviation from a frozen interface, decided
here rather than by the AAP. Every other route out of the module is closed by construction: the
bytecode reference check fails the build on any `metabase.compat.*` name outside the eight and on any
`clojure.*` name at all, and the string-literal scan closes the reflective equivalent.

**User-visible consequence.** On an instance running in a non-English locale, a caller who requests a
bookmark target that does not exist, or one they cannot read, or who sends an invalid `model`,
`id` or ordering element, receives these fragments in English inside an error surface the frontend
renders. Status codes, key names, key presence and every non-message field are unaffected, so no
client parses differently — the divergence is entirely in human-readable text.

**Why no gate sees it.** Both the Clojure aliases and the Gradle test tasks pin the locale:
`deps.edn:318-319` sets `-Duser.language=en -Duser.country=US` for the `:dev` alias, and
`backend/gradle.properties:58` sets the same two for every Gradle JVM. Under those pins the retained
`tru` call returns the untranslated source string, so retained and ported bodies agree exactly and
the differential comparison passes. This is why the item is recorded rather than left to be caught:
no amount of green CI will surface it.

**What a future fix requires.** A fifth facade operation — a translation call taking a message key
and arguments and returning the caller-locale string, resolved inside `clojure-compat` against
`metabase.util.i18n` — plus its addition to the eight-type allow-list, its own parity cases against
native `tru` under a non-English locale, and an AAP amendment to §0.9.1.1 and §0.9.2 authorizing the
widened interface. It is a small change to make and a decision that is not this pilot's to take.

**What is *not* on this list, so that nobody "fixes" it later.**

- `BOOKMARK_ALREADY_EXISTS_BODY` — `Bookmark already exists`. The retained source is a **bare
  string**, not a `tru` call (`src/metabase/bookmarks/api.clj:57`), so plain English here is correct
  parity. Routing it through i18n would *create* a divergence.
- `BookmarkValidationErrors.MESSAGE_MISSING_REQUIRED_KEY`, `MESSAGE_INVALID_TYPE`,
  `MESSAGE_MODELS_ENUM` and the `errors` describe strings. These come from Malli's own humanizer and
  describer, which Metabase does not translate, so English is what the retained stack emits too.

### 10.3 CLOSED 2026-08-26 — an explicit `null` was reported as an absent key

**What was measured, and what changed.** The retained schema distinguishes a key that is present with
value `null` from a key that is absent, and gives the two **different** messages. The ported side gave
the absent-key message for both, at all three levels of the `PUT /api/bookmark/ordering` body:

| Request body | Retained `specific-errors` | Ported, before | Ported, after |
| --- | --- | --- | --- |
| `{"orderings":null}` | `{"orderings":["invalid type, received: nil"]}` | `{"orderings":["missing required key, received: nil"]}` | identical to retained |
| `{"orderings":[{"type":"card","item_id":null}]}` | `{"orderings":[{"item_id":["value must be an integer greater than zero., received: nil"]}]}` | `{"orderings":[{"item_id":["missing required key, received: nil"]}]}` | identical to retained |
| `{"orderings":[{"type":null,"item_id":1}]}` | `{"orderings":[{"type":["should be either \"card\", \"dashboard\", \"collection\", \"document\" or \"exploration\", received: nil"]}]}` | `{"orderings":[{"type":["missing required key, received: nil"]}]}` | identical to retained |

Everything other than the message was identical throughout: status 400, the `specific-errors` /
`errors` envelope, the nesting depth, the array-versus-object shape at each level and the whole
`errors` map. The corresponding *absent*-key inputs — `{}`, `{"orderings":[{"type":"card"}]}` and
`{"orderings":[{"item_id":1}]}` — were byte-identical before the fix and still are; they are the
control, and they are in §10.6's inventory for that reason.

**Why the ported side could not tell the two apart.** `@NotNull` fires on the same state for both:
by the time Jakarta validation runs, Jackson has bound `null` either way and the constructor
parameter cannot say why. `BookmarkExceptionHandler.failureOf` therefore mapped `code == "NotNull"`
to `missing required key`, which was the only classification the information it held supported. The
retained implementation has the distinction because Malli walks the **decoded document**, not a bound
object, and an explicit `null` is a value in it.

**What closed it.** The decoded document is now carried to the translator, so the same distinction is
available on the ported side rather than reconstructed:

- `servlet/HostServletRequest` publishes the entity it presented under the request attribute
  `SUBMITTED_BODY_ATTRIBUTE`. It already buffered the body once, so this adds no read and no copy; the
  advice cannot re-read the stream, because the message converter has drained it.
- `web/BookmarkExceptionHandler` takes the context's own `JsonMapper`, both advice methods take the
  `HttpServletRequest`, and a three-state `SubmittedValue` — `Present(node)` (an explicit JSON `null`
  included), `Absent` (the containing object or array exists and the member does not) and `Unknown`
  (the path is deeper than the document's shape) — decides the message. `Absent` gets
  `missing required key`; `Present` gets the failing path's own invalid-value message, which the DTOs
  already published as constants; `Unknown` falls back to the pre-existing `@NotNull` classification,
  which is why nothing measured before this change moved.

No DTO constraint changed, and the envelope projection — `BookmarkValidationErrors`, `errors` +
`specific-errors`, `FIELD_ORDER` — is untouched. The earlier reading that this needed "a custom
constraint per field" was wrong about where the missing information was: it was in the request, not in
the constraint set.

**How it is asserted, and that the assertion is not vacuous.** All three rows are in
`BookmarkDifferentialResponseTest.putOrderingAgreesOnEveryMeasuredIdenticalCase`, under whole-response
equality like every other row in that harness — the pins that asserted the difference are gone.
`BookmarkControllerTest.theSubmittedValueAndItsPresenceAreRecoveredFromTheSubmittedBody` holds the
same three at module level and
`aGenuinelyAbsentKeyKeepsTheMissingRequiredKeyMessage` holds the controls. Reverting the message
selection to `code == CODE_NOT_NULL` alone failed one named case —
`expected: <{orderings=[invalid type, received: nil]}> but was:
<{orderings=[missing required key, received: nil]}>` — and the file was restored from a backup and
re-run green.

### 10.4 CLOSED 2026-08-26 — a non-string `type` was reported as a quoted string

**What was measured, and what changed.** Jackson coerces a JSON scalar to `String` for a
`String`-typed property before validation sees it, so the offending value was quoted in the message
where the retained schema reports it unquoted:

| Request body | Retained message | Ported, before | Ported, after |
| --- | --- | --- | --- |
| `{"orderings":[{"type":7,"item_id":1}]}` | `… or "exploration", received: 7` | `… or "exploration", received: "7"` | identical to retained |
| `{"orderings":[{"type":true,"item_id":1}]}` | `… or "exploration", received: true` | `… or "exploration", received: "true"` | identical to retained |

The elided prefix was identical in all six: `should be either "card", "dashboard", "collection",
"document"`. Status, envelope, key set and the `errors` describe string were identical too; the
divergence was the two quotation marks.

**What closed it.** The same mechanism as §10.3, used for the value rather than for the message: the
reported value now comes from the **JSON node in the submitted document**, not from the coerced
property or from `InvalidFormatException.value` — both of which hold a `String` by the time the advice
runs, which is exactly why the quotes appeared. `BookmarkValidationErrors.renderValue` gained a
`JsonNode` branch (`renderNode`) that reproduces `pr-str` over the keywordized decoded value
(`src/metabase/util/malli.cljc:23-27`): a JSON number renders as its digits, a boolean as `true` or
`false`, a string quoted and escaped as before.

A string that is not a member of the enum was **not** affected and still is not — `{"type":"CARD"}`
yields `received: "CARD"` from both — because there the submitted value is itself a string and quoting
it is correct. That row is §10.6's control for this fix.

**How it is asserted, and that the assertion is not vacuous.** Both rows are in
`putOrderingAgreesOnEveryMeasuredIdenticalCase` under whole-response equality, and in
`BookmarkControllerTest.theSubmittedValueAndItsPresenceAreRecoveredFromTheSubmittedBody`. Reverting the
value recovery to `fieldError.rejectedValue` / `rejectedValueOf(cause)` failed the numeric row by name
— `expected: … received: 7 … but was: … received: "7"` — plus §10.5's `"nope"` row, and the file was
restored from a backup and re-run green.

### 10.5 CLOSED 2026-08-26 — a value Jackson could not attribute was reported as `received: nil`

**What was measured, and what changed.** Only `InvalidFormatException` carries the offending value,
and by the time the advice ran the request body had been consumed and could not be re-read. Where
Jackson raised anything else the received value was rendered `nil`, while the retained implementation
prints the value it holds. Five shapes are affected, of which the first two were the originally
recorded pair and the last three were found by measuring the boundaries the fix's own renderer implies:

| Request body | Failing path | Retained message | Ported, before | Ported, after |
| --- | --- | --- | --- | --- |
| `{"orderings":"nope"}` | `orderings` | `invalid type, received: "nope"` | `invalid type, received: nil` | identical to retained |
| `{"orderings":[{"type":"card","item_id":99999999999999999999}]}` | `orderings[0].item_id` | `value must be an integer greater than zero., received: 99999999999999999999` | `… received: nil` | identical to retained |
| `{"orderings":{}}` | `orderings` | `invalid type, received: {}` | `invalid type, received: nil` | identical to retained |
| `{"orderings":{"a":1}}` | `orderings` | `invalid type, received: {:a 1}` | `invalid type, received: nil` | identical to retained |
| `{"orderings":[[1,2]]}` | `orderings[0]` | `invalid type, received: [1 2]` | `invalid type, received: nil` | identical to retained |

The `BigInt` row is worth reading twice. The retained answer is not "too large"; the value satisfies
`int?` but not the `Long` the column takes, and the message prints the digits it holds. **The retained
string carried no `N` suffix in an earlier revision of this table, and that was an error in the
document rather than in the code**: §9.3 asserts the message through the composed stack and measured it
without one. The ported renderer now reproduces that, and the reason is worth recording because it
looks like an inconsistency: Jackson yields `java.math.BigInteger` for a beyond-`Long` integer, and
`java.math.BigInteger` has no `print-method`, so Clojure prints it bare — the `N` belongs to
`clojure.lang.BigInt`, which is a different class. `java.math.BigDecimal` keeps its `M`, because
Clojure's decimal literal *is* that class and `print-method` covers it.

The last three rows are also where the keywordizing matters: the retained decoder produces a map with
**keyword** keys, so `{"a":1}` prints `{:a 1}` rather than `{"a" 1}`.

**What closed it.** The same submitted-document mechanism as §10.3 and §10.4, plus the renderer that
`pr-str`'s a container. `BookmarkValidationErrors.renderValue`'s `JsonNode` branch recurses through
`renderSequence` and `renderMap`: `nil` for a JSON null, quoted-and-escaped for a string, digits of any
magnitude for an integral number, Clojure's rendering for a floating-point one (`1.5`), `true`/`false`
for a boolean, `[1 2]` — space-separated, no commas — for an array, and `{}` / `{:a 1}` with
keywordized keys and `, ` between entries for an object. It is Kotlin rather than a call into Clojure's
printer because AAP §0.2.4's seam gates forbid any `clojure.*` reference *or string literal* inside
`backend/bookmarks`.

Three branches of that renderer — `##Inf` / `##-Inf` / `##NaN` — are unit-exercised by name in
`BookmarkControllerTest` and **unreachable from the wire**, which is not the same claim this paragraph
made before 2026-08-27. It said JSON cannot express those values; JSON can — `1e400` is a legal token
that parses to a `Double` infinity, and the retained leg answers `received: ##Inf` for it. What the
module never receives is a non-finite *number*: the host parses the body and compat re-encodes it with
the host's own Cheshire, which writes a non-finite double as the JSON **string** `"Infinity"`. So these
branches are correct, are exercised where they can be, and are not what answers `1e400` on the wire.
§10.14 records what does.

**How it is asserted, and that the assertion is not vacuous.** All five rows are in
`putOrderingAgreesOnEveryMeasuredIdenticalCase` under whole-response equality, and in
`BookmarkControllerTest.theSubmittedValueAndItsPresenceAreRecoveredFromTheSubmittedBody`, which
additionally covers two renderer shapes no wire case reaches — a nested `{:a [1 {:b nil}]}` and a
string needing escapes. `BookmarkControllerTest`'s own invalid-type expectation moved from
`received: nil` to `received: "nope"` in the same change, which is the module-level record that this
row was closed rather than reinterpreted. Reverting the value recovery failed the `"nope"` row by name
alongside §10.4's numeric row.

### 10.6 What was measured and found identical, including three items previously recorded as deviations

**Identical — the ten bodies §10.3, §10.4 and §10.5 recorded as divergent.** Closed on 2026-08-26 and
folded into this inventory, because after the fix they are exactly what this section is for: measured,
identical, and a baseline a future change to the error path would break. Each is asserted as
**whole-response** equality in `BookmarkDifferentialResponseTest.putOrderingAgreesOnEveryMeasuredIdenticalCase`,
not as an equal `specific-errors` message in isolation, so the status, the header allow-list, the key
set, the nesting and the whole `errors` map are held too:

| Case | Request body | Failing path | Both implementations, `specific-errors` message | Was §10 |
| --- | --- | --- | --- | --- |
| C1 | `{"orderings":null}` | `orderings` | `invalid type, received: nil` | 10.3 |
| C2 | `{"orderings":[{"type":"card","item_id":null}]}` | `orderings[0].item_id` | `value must be an integer greater than zero., received: nil` | 10.3 |
| C3 | `{"orderings":[{"type":null,"item_id":1}]}` | `orderings[0].type` | `should be either "card", "dashboard", "collection", "document" or "exploration", received: nil` | 10.3 |
| C4 | `{"orderings":[{"type":7,"item_id":1}]}` | `orderings[0].type` | the enum message, `received: 7` — unquoted | 10.4 |
| C5 | `{"orderings":[{"type":true,"item_id":1}]}` | `orderings[0].type` | the enum message, `received: true` | 10.4 |
| C6 | `{"orderings":"nope"}` | `orderings` | `invalid type, received: "nope"` | 10.5 |
| C7 | `{"orderings":{}}` | `orderings` | `invalid type, received: {}` | 10.5 |
| C8 | `{"orderings":{"a":1}}` | `orderings` | `invalid type, received: {:a 1}` — keywordized key | 10.5 |
| C9 | `{"orderings":[[1,2]]}` | `orderings[0]` | `invalid type, received: [1 2]` — the leaf is a one-element array of messages nested one array level deep, on both legs | 10.5 |
| C10 | `{"orderings":[{"type":"card","item_id":99999999999999999999}]}` | `orderings[0].item_id` | `value must be an integer greater than zero., received: 99999999999999999999` — bare digits, no `N` | 10.5 |

No ordering row is written on any of the ten, on either leg, and the harness asserts the acting user's
owned-row counts on the way out of every fixture.

**Closed — `item_id: 1.5` is rejected, identically.** A source comment previously recorded this as a
limitation, on the grounds that Jackson truncates `1.5` to `1` before validation. It does not any
more: `config/JacksonConfig.kt` disables `ACCEPT_FLOAT_AS_INT`, and both implementations answer 400
with the same body,

```json
{"specific-errors":{"orderings":[{"item_id":["value must be an integer greater than zero., received: 1.5"]}]},
 "errors":{"orderings":{"item_id":"value must be an integer greater than zero."}}}
```

and no ordering row is written. It is recorded here as closed rather than deleted so that a reader who
finds the old comment in history does not reopen it.

**Everything else the measurement covered matched.** These are not deviations, and each is listed so
that a future change to the DTOs or to Jackson's configuration has a baseline to break:

| Case | Both implementations | Why |
| --- | --- | --- |
| `{}` — absent `orderings` | `{"orderings":["missing required key, received: nil"]}` | — |
| `{"orderings":[{"type":"card"}]}` — absent `item_id` | `{"orderings":[{"item_id":["missing required key, received: nil"]}]}` | — |
| `{"orderings":[{"item_id":1}]}` — absent `type` | `{"orderings":[{"type":["missing required key, received: nil"]}]}` | — |
| `{"orderings":[{"type":"CARD","item_id":1}]}` | `should be either …, received: "CARD"` | the value is a string on both sides, so quoting it is correct |
| `{"orderings":[{"type":"card","item_id":"12"}]}` | accepted, coerced to `12` | the retained decoder includes Malli's `string-transformer` (`src/metabase/api/macros.clj:305-307`) |
| `{"orderings":[{"type":"card","item_id":1,"junk":2}]}` | accepted, `junk` dropped | the retained decoder ends with `strip-extra-keys-transformer` (`src/metabase/api/macros.clj:319`), and a Malli param map drops undeclared keys rather than rejecting them |
| `POST /api/bookmark/bogus/1` | `{"model":["should be either …, received: \"bogus\""]}` | identical **at the validator**, and unreachable through the router on the retained side — see the note below and §10.8 |
| `POST /api/bookmark/card/0` | `{"id":["value must be an integer greater than zero., received: 0"]}` | as above |
| `POST /api/bookmark/card/abc` | `{"id":["value must be an integer greater than zero., received: \"abc\""]}` | as above |

**The last three rows are true of the two validators and false of both request paths, and §9.3 found
the difference.** `decode-and-validate-params` produces the retained body above when it is called;
through the mounted route map it never is, because `defendpoint` infers a clout route regex from the
same schema and a non-matching `model` or `id` fails to match the route. Both stacks now answer the
host's 404 by declining, which is what §10.8 records and closes. The rows are kept — they are a real,
measured statement about the two validators, and they are what a request that satisfies the route
pattern but not the schema still receives on both sides, which `POST /api/bookmark/card/9999…`
demonstrates in §10.8 — but they are **not** evidence of request-level parity for these three paths,
because neither implementation reaches its validator with them. §10.8 is.

**Two cases the module never sees, so it cannot diverge on them.** Both are answered by the host
before the route map is consulted, for the ported and the retained implementation alike:

| Case | Who answers, and with what |
| --- | --- |
| A body that is not parseable JSON | `wrap-json-body` (`src/metabase/server/handler.clj:90`, outermost of the two JSON middlewares relative to the app handler) parses the body before dispatch and, on a `JsonParseException`, returns 400 with `{"error": "<message> at <line>:<column>"}` itself (`src/metabase/server/middleware/json.clj:101-112`). No request with a malformed body reaches any handler |
| An unmatched path, or an unmatched method on a known path | `BookmarksModule.handle` matches the request against its four published operations and **declines** anything else by returning no response, so the host's `not-found-handler` answers (`src/metabase/api_routes/routes.clj:150-156`) — exactly where the retained namespace handler's `(respond nil)` (`src/metabase/api/macros.clj:773-775`) also lands. The retained 404 is reused rather than reproduced, localization included, so there is no Kotlin string to diverge and **no 405 anywhere** |

**Identical — the request `Accept` header is ignored, on all four operations.** Measured 2026-08-26 on
QA finding F4-1, and the reason it needed a fix rather than a note is in the third column: a
negotiating module answers 406 from `AbstractMessageConverterMethodProcessor` **after** the handler has
returned, so on `POST` the bookmark row is committed and the caller is told the request failed.

| Request | Both implementations, under `Accept: text/plain`, `application/xml`, `*/*` and `application/json` alike | Ported, before |
| --- | --- | --- |
| `GET /api/bookmark` | 200, `Content-Type: application/json;charset=utf-8`, the JSON list | 406 `text/plain` — `Acceptable representations: [application/json, …].`, plus a Spring `Accept:` response header, for the two unsatisfiable values |
| `POST /{model}/{id}` | 200, the raw inserted row | the same 406, **with the row committed** |
| `DELETE /{model}/{id}` | 204, no body | 204 — unaffected, because there is no body to convert |
| `PUT /ordering` | 204, no body | 204 — as above |

The retained stack has no negotiation to reproduce: `wrap-streamed-json-response*` serializes any
collection body unconditionally and never reads `Accept`
(`src/metabase/server/middleware/json.clj:56-68`). `config/WebConfig.configureContentNegotiation` now
says the same thing to Spring — `ignoreAcceptHeader(true)` and
`defaultContentType(MediaType.APPLICATION_JSON)` — so the module's `Content-Type` is decided by what it
produces, not by what the caller asked for. The explicit plain-text error bodies are unaffected and
were re-measured under both hostile values: `Not found.`, `You don't have permissions to do that.` and
`Bookmark already exists` still go out as `text/plain;charset=UTF-8`, and the validation 400 still as
JSON. Sixteen differential cases (four operations × four `Accept` values) plus four module-level cases
assert it, and the `POST` cases assert the committed row set on each leg — the assertion the "before"
column above is the reason for. Replacing the two configurer calls with a no-op failed the `GET` and
`POST` cases with `expected: <200> but was: <406>`.

**Identical — a request media type the retained JSON middleware would not decode.** Measured
2026-08-26 on QA finding F4-2. The retained rule is `parse-json-or-exc`
(`src/metabase/server/middleware/json.clj:93-103`): the body is decoded only when the content type
matches `^application/(.+?\+)?json`, and otherwise `:body` is left unparsed, so `request-body`
(`src/metabase/api/macros.clj:607-612`) hands the endpoint no body parameter at all and the frozen
schema answers the same 400 it answers for `{}`.

| Request media type on `PUT /ordering` | Both implementations | Ported, before |
| --- | --- | --- |
| `text/plain`, `text/plain;charset=UTF-8`, `application/xml`, `application/x-www-form-urlencoded`, and no `Content-Type` at all | 400, `{"specific-errors":{"orderings":["missing required key, received: nil"]},"errors":{"orderings":"sequence of map where {:type -> <enum of card, dashboard, collection, document, exploration>, :item_id -> <value must be an integer greater than zero.>}"}}` | 415 `text/plain` — `Content-Type 'text/plain;charset=UTF-8' is not supported.` and, with no header, the `application/octet-stream` form of the same, plus a Spring `Accept:` response header |
| `Application/json` — a casing variant | the same 400: `parse-json-or-exc`'s regex has no `(?i)` flag, so the retained leg does not decode it either | 204 — the seam passed the header through and Spring's parser is case-insensitive |
| `application/json`, `application/json;charset=UTF-8`, `application/vnd.api+json`, `application/jsonx`, each with a valid ordering body | 204, the ordering written — the retained regex is anchored only at its start, which is why the last one is admitted rather than refused | 204 for the first three; 415 for `application/jsonx` |

`servlet/HostServletRequest` reproduces the rule at the seam: a refused media type is **presented** to
Spring as `application/json` with a zero-length entity, and an admitted one is canonicalized to
`application/json` so Spring's converter can read the end-unanchored variants the retained regex lets
through. The arriving header and bytes are kept for `getCharacterEncoding` and `parseParameters`,
mirroring `wrap-params` running regardless of the JSON rule. No row is written on any refusal on either
leg, which the differential cases measure by listing the caller's rows before and after rather than by
assuming it; bodiless `GET` and `DELETE` are unaffected, asserted directly. Sixteen differential cases
(six refused bodiless, the same six carrying a body, four admitted) and three module-level cases assert
it.

**One comparison in that set is not sent identically to the two legs, and the reason is a property of
the retained code rather than a concession.** For a refused media type *carrying* an entity, production
hands `request-body` a Jetty `HttpInput`, which it discards (`src/metabase/api/macros.clj:611`), so the
retained endpoint is entered with `{}` — provably the same state a bodiless request produces, by the
other branch of the same `or`. This harness cannot build an `HttpInput`; a mock request's `:body` is a
`ByteArrayInputStream`, which `request-body` would hand to the validator *as* the parameter map. So the
retained leg is sent the request that reproduces production's state and the ported leg the request
production actually receives. Sending both the body would compare the port against a retained behaviour
that exists only in the harness — failing a correct port and passing a broken one — and omitting the
case would leave the half of the finding QA actually reproduced unmeasured.
`aBodyPresentRefusedMediaTypeMatchesTheRetainedRefusal` carries that reasoning in its own KDoc, so it
cannot be read as an oversight at the call site either.

Both halves of the seam rule were shown non-vacuous by perturbation: removing the refusal branch failed
with `expected: <400> but was: <415>`, and removing the canonicalization failed with
`expected: <204> but was: <415>`. The one media type that does **not** reach equality is the
form-encoded body carrying an `orderings` field — §10.11.

**Identical — every null-bodied 204 carries `Content-Type: application/json;charset=utf-8`.** Measured
2026-08-26 on QA finding F4-5, which expected no `Content-Type` on a 204. Both legs emit it, with zero
body bytes, on all four of `DELETE` of an existing bookmark, `DELETE` of one that does not exist, `PUT
/ordering` with `[]` and `PUT /ordering` with a populated list.

It is not the module's header. `add-content-type*` assigns `"application/json; charset=utf-8"` to
every `/api/` or `/auth/` response whose body is not a string and which carries no `Content-Type`, 204s
included (`src/metabase/server/middleware/misc.clj:36-41`); Jetty renders it without the source's
space. The module contributes nothing — `BookmarkResponses.noContent()` in
`web/BookmarkExceptionHandler.kt` is `ResponseEntity.noContent().build()`, with no media type — and the
independent evidence is that `DELETE /api/session`, which has no Kotlin involvement at all, carries the
same header.

**No production code was written for this row, deliberately.** Suppressing the header means changing
that middleware, which is outside AAP §0.3.1's ten-file allow-list and would strip it from every 204 in
the product — AAP §0.9.2's MUST-preserve "no change to any endpoint outside `/api/bookmark`". What was
written instead is the pin: `theNoContentResponsesAgreeOnTheirContentType` asserts, for each of the
four, 204 with zero body bytes and the two legs' `Content-Type` equal **and non-null**, so a header that
disappeared from both legs is reported as a retained-middleware change to be re-recorded rather than
passing as two equal nulls.

**Identical — an unexpected failure's 500 envelope, now sanitized on both legs.** Measured
2026-08-26 on QA finding F4-4, which expected a sanitized, implementation-neutral 500. Trigger: `PUT
/ordering` carrying the same element twice, which violates `unique_bookmark_user_id_type_item_id`.

*What was measured before the route error boundary existed:* both legs answered 500 with
`Content-Type: application/json;charset=utf-8` and a body whose top-level keys were exactly `cause`,
`message`, `trace` and `via`; both disclosed the failing `INSERT INTO bookmark_ordering`, the
constraint name and driver/library frames (retained 24,893 bytes, ported 22,118); neither disclosed a
credential, the JDBC URL or a filesystem path. That is the retained platform's envelope, not the
module's: `api-exception-response` returns `(Throwable->map e)` for any exception carrying no
`:status-code` unless `hide-stacktraces` is on (`src/metabase/server/middleware/exceptions.clj:29-60`),
and the setting's default is `false` (`src/metabase/server/settings.clj:100-106`), while
`catch-api-exceptions` wraps every endpoint in the product.

*What is measured now.* `metabase.compat.RingEntryPoint.errorBoundary` (QA findings P6-1 and P7-1)
closes the disclosure at this route without touching the retained middleware, and — the detail that
keeps this row a parity row rather than a divergence — it wraps **both** arms of the
`mb.bookmarks.impl` switch in `src/metabase/api_routes/routes.clj`. So an unhandled failure on either
leg answers 500 with a body of exactly `message` and `error_id`
(`{"message":"Something went wrong","error_id":"<uuid>"}`), the two legs remain byte-identical to each
other, and the diagnostics go to a protected ERROR record on `metabase.compat.error-boundary` carrying
the same `error_id` as the correlation handle. Every response the retained middleware would have
rendered without disclosing anything — every 4xx this document compares — is passed through
untouched, which is why no other row here moved. `hide-stacktraces=true` still yields the platform's
own byte-identical `{"message":"Something went wrong"}` (34 bytes). The data behaviour is unchanged
too: 0 ordering rows remain after the forced failure on both legs, which is §0.7.2's deliberately
non-atomic replacement.

**Sanitizing only the ported leg would have created precisely the divergence AAP §0.2.4 and §0.10.2
forbid**, and changing `exceptions.clj` or the setting's default is outside AAP §0.3.1's ten-file
allow-list and would change every endpoint in the product — AAP §0.9.2's MUST-preserve "no change to
any endpoint outside `/api/bookmark`". Wrapping both arms at the one route the allow-list does admit
(`routes.clj`, value only) is what makes the fix scoped and the parity exact at the same time. The
product-wide question — whether `hide-stacktraces` should default to true for every other endpoint —
is untouched and still belongs to a change that owns `src/metabase/server/**`. Asserted by
`BookmarkDifferentialResponseTest`'s Region 17, which drives a real database fault through the full
production middleware composition on both legs and holds the sanitized body, the absence of every
forbidden disclosure, and the unchanged 4xx parity.

### 10.7 Deviation E — one line of the retained deny path is not reproduced, and it is not on the wire

§10.2, the one accepted deviation above, is wire-visible. This one is not, and it is recorded here
because `BoundaryFacadeImpl`'s KDoc points at this section for it rather than leaving it as a comment
nobody outside that file will read.

`api/read-check` does three things on a permission failure, in this order
(`src/metabase/api/common.clj:339-346`): it logs `Read permissions failure: %s` with the 403's
message, it publishes `:event/read-permission-failure` carrying
`{:user-id ... :object ... :has-access false}`, and it rethrows.

| Retained step | Ported | Where |
| --- | --- | --- |
| `log/errorf "Read permissions failure: %s"` (`:342`) | **not reproduced** | — |
| `events/publish-event! :event/read-permission-failure` (`:343-345`) | reproduced | `BoundaryFacadeImpl.publishReadPermissionFailure` |
| rethrow, becoming a 403 | reproduced as the value `AccessResult.Denied`, which the module maps to the same 403 | `web/BookmarkExceptionHandler.kt` |

**Why the publish is reproduced and the log line is not.** The publish has a persistent consequence
— `src/metabase/view_log/events/view_log.clj:229-240` writes a `view_log` row for a denied
`:model/Card` or `:model/Dashboard` read — so omitting it would have made the ported endpoint record
less than the retained one on a security-relevant event, which no reading of AAP §0.9.2's
MUST-preserve on permission enforcement supports. `BoundaryFacadeParityTest`'s Region 12b asserts it
differentially: for the same fixture under the same principal it counts the permission-failure
`view_log` rows the facade's call adds and the rows `read-check`'s call adds, and requires them
equal — with a non-vacuity assertion that at least one case produced a row, since two zeroes are
equal too.

The log line has no persistent consequence and two obstacles, either of which would be sufficient.
`backend/clojure-compat` declares no logging dependency at all — the ported module's own logs reach
the host's Log4j 2 through SLF4J from inside the child-first classloader, and compat has no such
binding — and `metabase.util.log` is not on AAP §0.5.2's production allow-list. Beyond that there is
nothing to log: the retained line interpolates the 403 exception's message, and the facade returns a
value instead of throwing, so no such message exists at that point.

**User-visible consequence.** None on the wire. The response is identical, the audit row is
identical, and an operator reading `view_log` sees what they saw before. What is missing is one
`ERROR`-level line in the application log for a denied read, which is diagnostic output rather than a
record: the event it accompanies is published, so nothing is lost that anything queries.

**What closing it would need.** A logging capability on the boundary — either `metabase.util.log` on
compat's allow-list plus a logging dependency in that module, or a log operation on the facade, which
is a frozen interface (AAP §0.9.1.1, §0.9.2) and so an AAP amendment. Neither is warranted for
diagnostic output whose accompanying event is already reproduced.

### 10.8 CLOSED — an invalid `model` or `id` is a 404 by declining, on both sides

**This entry was the one OPEN divergence in §10. It is closed in the module, not in this document,
and the measurement below is the whole reason it was closed rather than accepted.** It is kept —
rather than deleted — because the retained behaviour is counter-intuitive enough that a later reader
looking at `src/metabase/bookmarks/api.clj:50-52` will conclude the answer ought to be a 400, and
because §9 and §10.6 previously said so.

**What was measured, and what changed.** Both legs of the harness in §9.3, `POST` and `DELETE`, one
fixture per leg per case:

| Request | Retained | Ported, before | Ported, after |
| --- | --- | --- | --- |
| `POST /api/bookmark/bogus/1` | **404**, leaf *declined* — the host's own `API endpoint does not exist.`, a `deferred-tru` and therefore localized (`src/metabase/api_routes/routes.clj:150-156`) | **400**, leaf *answered* — the JSON validation envelope whose `specific-errors` is `{"model":["should be either …, received: \"bogus\""]}` | **404**, leaf *declined*, same host body |
| `POST /api/bookmark/card/0` | **404**, same host body, same decline | **400**, `{"id":["value must be an integer greater than zero., received: 0"]}` | **404**, same host body, same decline |
| `POST /api/bookmark/card/-1` | **404**, same | **400**, the same shape | **404**, same |
| `POST /api/bookmark/card/abc` | **404**, same | **400**, `received: "abc"` in the same shape | **404**, same |
| `POST /api/bookmark/card/007` | **404**, same | **404** `Not found.` — the module read it as card **7** and asked the facade | **404**, same |
| `POST /api/bookmark/CARD/1` | **404**, same | **400**, the `model` envelope above | **404**, same |
| `POST /api/bookmark/card/%31` | **404**, same | **404** `Not found.` — Spring percent-decoded it to card **1** | **404**, same |
| `DELETE` on any of those seven | **404**, same host body, same decline | **400** or, for `/card/007` and `/card/%31`, **204** with no entity — a bookmark row was actually deleted | **404**, same host body, same decline |

`DELETE /api/bookmark/card/007` is the row that settles the reading: 204 against 404, with a write.
Two of these seven were never in the original four, and neither was reachable by reasoning about the
schema — `/card/007` because `parseLong` silently accepts a leading zero the route regex refuses, and
`/card/%31` because clout matches **before** `decode-route-params` percent-decodes
(`src/metabase/api/macros.clj:742`) while Spring decodes before binding. They were found by measuring
the boundaries the fix's own patterns imply, which is why the fix was not written from the four rows
alone.

**Why the retained side answers 404.** `defendpoint` does not hand the path parameters to Malli and
leave the routing alone: it **infers a clout route regex from the same route-params schema**
(`inferred-route-regexes`, `src/metabase/api/macros.clj:179-205`, via `->matching-regex`,
`src/metabase/api/common/internal.clj:34-64`) and compiles the route with it
(`clout/route-compile`, `src/metabase/api/macros.clj:736-737`). `Models` becomes
`card|dashboard|collection|document|exploration` and `ms/PositiveInt` contributes its own explicit
`:api/regex`, `[1-9]\d*` (`src/metabase/util/malli/schema.clj:138-146`), which `->matching-regex`
returns in preference to anything it would derive (`src/metabase/api/common/internal.clj:42-46`).
Clout wraps each pattern in a group, builds one pattern for the whole path and matches it with
`Matcher.matches`, so both are whole-segment constraints and neither folds case. A request that fails
either matches no route: `find-matching-handler` returns nothing, the namespace handler calls
`(respond nil)` (`src/metabase/api/macros.clj:773-775`), and the host's `not-found-handler` answers.
The Malli refusal at `src/metabase/bookmarks/api.clj:50-52` is **unreachable through the router** — it
can only be reached by calling the validator directly, which is exactly what §10.1's measurement did
and why §9 and §10.6 previously stated 400.

**Why the ported side answered 400, and what closed it.** `BookmarksModule`'s operation matcher
treated a `{placeholder}` as any one non-empty path segment, so `POST /{model}/{id}` and
`DELETE /{model}/{id}` owned every path above; the module dispatched them into Spring and Jackson and
Jakarta validation produced the envelope — correct behaviour for a request the module owns, and the
ownership was what differed. The matcher now holds each parameter to the pattern its own published
operation carries — `"POST /{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}"`
and its `DELETE` twin in `BookmarksModule.OPERATIONS`, which §10.9 explains is also where
`ScopeGuard` reads them from: `{model}` to the five target kinds, built from
`BookmarkTargets.WIRE_NAMES` — itself derived from `TargetKind`'s members, so a sixth target extends
both the vocabulary and the route pattern from one place — and `{id}` to `[1-9][0-9]*`, matched
whole-segment against the **raw** relative path so `%31` is tested as it arrived rather than as `1`.
The module returns no response, `ScopeGuard` passes the unmatched request through, and the host's own
404 answers on both legs, from the same handler, with the same localized body. There is no new Kotlin
string and no second 400 path.

**What the patterns deliberately still ADMIT, measured on both legs.** `[1-9]\d*` constrains the
shape of `{id}` and says nothing about its magnitude, which is the retained contract and not an
oversight:

| Request | Both legs |
| --- | --- |
| `POST /api/bookmark/card/99999999999999999999` | **400**, and the same envelope on both: `{"specific-errors":{"id":["value must be an integer greater than zero., received: \"99999999999999999999\""]},"errors":{"id":"value must be an integer greater than zero."}}`. The retained decoder cannot parse it as an integer and `[:int {:min 1}]` rejects it; `web/BookmarkController.validatedTargetOf` reproduces that with `String.toLongOrNull` |
| `DELETE /api/bookmark/card/99999999999999999999` | **400**, the same envelope |
| `POST /api/bookmark/card/2147483648` | **404** `Not found.` — `Int.MAX_VALUE + 1` is a valid `[:int {:min 1}]` value that no item-id column holds, so the read check finds nothing |
| `DELETE /api/bookmark/card/2147483648` | **204**, no entity — the delete path never inspects how many rows it removed (`src/metabase/bookmarks/api.clj:64-74`) |

This is why the controller's own `{model}`/`{id}` validation is live production code and must not be
deleted as unreachable: the first two rows reach it on both implementations. It is also why
`BookmarkControllerTest` still asserts the full 400 envelope — it dispatches the
`DispatcherServlet` directly, which is the only way to reach the `{model}` failure and the
aggregation of both failures into one body. The retained shape is the same two-layer arrangement: a
real schema at `api.clj:50-52` that the router makes unreachable.

**How it is now asserted.** `BookmarkDifferentialResponseTest.invalidRouteParametersAreDeclinedByBothLegs`
compares the two legs field by field over 16 cases — `POST` and `DELETE` times the seven paths above
plus the over-long path as the control for the segment-count rule — requiring each leg independently
to have *declined* and to carry the host's body, which is what separates "the host answered its own
404" from "the module invented one".
`BookmarkDifferentialResponseTest.idsThatTheRoutePatternAdmitsAreAnsweredIdentically` does the same
for the four admitted rows. `ModulePackagingTest`'s section 4.7 asserts the declines against the
**shaded** artifact in its own child loader, with no facade call and no connection asked of an
exploding `DataSource`, and keeps `/card/99999999999999999999` as the row that must still be
answered. `BookmarkControllerTest.aRequestOutsideThePublishedOperationsIsDeclined` covers all seven
through `module.handle`. The pinned-divergence test this section used to name is gone: the parity is
asserted now, not the difference.

### 10.9 CLOSED — a restricted-scope token is treated identically where the retained router declines

**This was Deviation F, the last OPEN entry in §10, and it is closed in `backend/clojure-compat` and
`backend/bookmarks` rather than in this document.** It is kept as a closed record for one reason: the
fix changed the grammar of the `operations` strings every module publishes and both of its
cross-checks read, so a later module author needs the measurement that forced it.

**What was measured, before and after.** The §9.3 harness, with `:token-scopes` on the request map
alongside `:rasta`'s session. The key survives authentication because `merge-current-user-info`
merges the request first and session info carries no `:token-scopes`
(`src/metabase/server/middleware/session.clj:345-364`):

| Request, with `:token-scopes #{"agent:query"}` | Retained | Ported, before | Ported, after |
| --- | --- | --- | --- |
| `POST /api/bookmark/bogus/1` | **404**, leaf declined, the host's `API endpoint does not exist.` | **403**, `{"error":"scope_not_permitted","message":"Scoped tokens cannot access this endpoint."}` | **404**, leaf declined, same host body |
| `DELETE /api/bookmark/card/0` | **404**, same | **403**, same body | **404**, same host body, same decline |
| `GET /api/bookmark` — a matched operation | **403**, `scope_not_permitted` | **403**, identical | **403**, identical |
| `POST /api/bookmark/card/1/extra` — outside the guard's grammar too | **404**, declined | **404**, identical | **404**, identical |
| `POST /api/bookmark/bogus/1` with `:token-scopes #{::scope/unrestricted}` | **404**, declined | **404**, identical | **404**, identical |

The last three rows were the bound on it and are unchanged by the fix, which is the point of keeping
them: the check still fires on an operation the router routes, and a request outside the grammar
entirely was never the guard's business.

**Why the two rows diverged.** `ScopeGuard` parsed the same published `OPERATIONS` strings the module
publishes, but treated every `{parameter}` as one non-empty segment, so it matched `POST /bogus/1`,
applied `ensure-scopes-checked`, and that middleware answered 403 before `BookmarksModule` was ever
asked whether it owns the request (`src/metabase/api/macros/scope.clj:61-82`). On the retained side no
route matches, so no per-endpoint middleware runs at all and the host's 404 answers. Closing §10.8 had
given the module the route-parameter patterns and left the guard without them; the two matchers read
the same strings and disagreed about what they meant.

**No caller could observe it, and it was still a defect.** A session caller carries no `:token-scopes`
at all and an unscoped JWT carries the `::unrestricted` sentinel
(`src/metabase/api/macros/scope.clj:74-78`), so the only caller who could reach it was one holding a
restricted-scope token — exactly the caller class the control exists to constrain. AAP §0.5.2
introduces the operation-aware guard in those terms: `defendpoint`'s middleware runs only after an
operation has matched, so a scoped token asking for something the router does not route "falls through
to the router's own 404", and "a guard wrapped around the whole prefix would turn those into a 403,
changing observable behaviour for exactly the callers the control exists to constrain." A guard that is
operation-aware but parameter-blind is that same change of observable behaviour at a finer
granularity, and AAP §0.2.4 freezes the wire format *and its security controls*.

**What closed it: one grammar, read by both matchers.** A published path segment may now be a literal,
`{name}` for any one non-empty segment, or `{name:pattern}` for one segment matching `pattern` whole —
anchored (`Matcher.matches`), case-sensitive, applied to the **raw** undecoded segment, compiled once
when the operation is parsed. `ModuleHandler.operations` documents the grammar and why the third form
exists; `ScopeGuard.Operation` compiles it; `BookmarksModule` publishes it:

```text
GET /
POST /{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}
DELETE /{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}
PUT /ordering
```

Three properties of that choice are deliberate. The SPI shape AAP §0.4.5 sketches is unchanged — no
new `ModuleHandler` member, so the eight-type seam is untouched and the pattern travels with the
operation that owns it rather than in a parallel table. `BookmarksModule`'s own ownership matcher now
compiles its patterns **from those same published strings**, so the module-private pattern map is gone
and the two matchers cannot disagree by construction; that single source of truth is the fix, not a
side effect of it. And the model alternation is still built from `BookmarkTargets.WIRE_NAMES`, itself
derived from `TargetKind`'s members, so a sixth target extends the vocabulary, the module's route
pattern and the guard's in one edit. A malformed specification still fails loudly at parse time,
naming the specification and the reason, an unparseable pattern included — a published operation
nobody can parse would either drop the scope check or make a live route unreachable, and neither may
happen quietly. The braces that delimit a segment are therefore not available inside a pattern, which
is why a repetition count is written `[0-9][0-9]?` rather than `[0-9]{1,2}`.

`OpenApiDescriptors` is untouched: OpenAPI keeps publishing `{model}` and `{id}` with their schemas,
which is its own grammar and not this one. The controller's `{model}`/`{id}` validation is untouched
too, and is still live production code for the ids the route pattern admits (§10.8's admitted rows).

**How it is asserted.** `BookmarkDifferentialResponseTest.aRestrictedTokenIsTreatedIdenticallyOnBothLegs`
compares all five rows above field by field, like every other row in that harness — the pin that
asserted the difference is gone, and what replaced it is ordinary cross-leg equality with the expected
status stated once for both legs. `RingEntryPointTest` holds the guard itself to both halves of the
boundary: a matched, pattern-satisfying operation with a narrow token is refused, one whose parameter
fails the pattern is passed through to the declining module, the pattern is matched whole, raw and
case-sensitively, and each malformed form of the new grammar fails with its own message.
`BookmarkControllerTest` and `ModulePackagingTest` assert the exact published strings — the latter
against the shaded artifact in its own child loader. §9.3 records the two perturbations that showed
these are not vacuous, one on each side of the seam.

### 10.11 Deviation F — a form-encoded body carrying an `orderings` field

**Found while closing §10.6's request-media-type row on 2026-08-26, not by QA, and measured rather
than left as a suspicion.** It is the one media type where reproducing `parse-json-or-exc` alone is not
enough to reach equality.

All three rows below were measured on 2026-08-26 against two running instances — one per
implementation, `-Dmb.bookmarks.impl=clojure` for the retained leg — over the same PostgreSQL
application database. The `specific-errors` message is quoted; the surrounding envelope is identical in
every row and is not repeated.

| Request body, `Content-Type: application/x-www-form-urlencoded` | Retained | Ported | |
| --- | --- | --- | --- |
| `orderings=nope` | 400, `invalid type, received: "nope"` (248 B) | 400, `missing required key, received: nil` (251 B) | differs |
| `orderings=` | 400, `invalid type, received: ""` (244 B) | 400, `missing required key, received: nil` (251 B) | differs |
| `zzz=1` — no `orderings` field | 400, `missing required key, received: nil` (251 B) | 400, `missing required key, received: nil` (251 B) | **identical** |

Status, the `specific-errors` / `errors` envelope, its key set, its nesting and the whole `errors` map
are identical in all three; only the humanized message differs, and only in the two rows where the form
actually carries an `orderings` field. No ordering row is written on any of the six requests — measured
directly against `bookmark_ordering` after each, on both legs.

**The third row bounds the deviation, so it is recorded rather than left out.** It is not the media type
that divides the legs: a form-encoded body with no `orderings` field agrees byte for byte. What divides
them is `wrap-params` having a field to hand the retained schema. The second row exists for the same
reason in the opposite direction — a valueless field yields `{:orderings ""}` on the retained side, so
its message is `invalid type, received: ""` rather than the first row's, and a single pinned case would
have left that unmeasured.

**Why the retained side sees a value at all.** `wrap-params` runs **before** `wrap-json-body` in the
retained chain (`src/metabase/server/handler.clj`), so a form-encoded entity is parsed into
`:form-params` whatever the JSON middleware then decides, and `request-body` prefers those parameters
over the body (`src/metabase/api/macros.clj:607-609`). The retained endpoint is therefore handed the
form's own key/value pairs — `{:orderings "nope"}` — and the schema reports what it finds there. The
ported seam reproduces `parse-json-or-exc`'s rule alone, so it presents an empty JSON entity and the
schema reports an absent key.

**Why it is accepted rather than fixed.** Reproducing `wrap-params` at the seam means the adapter
synthesizing a JSON document out of form fields — inventing a body the client did not send, with its own
coercion rules to get wrong — for a media type no `/api/bookmark` client uses, which the OpenAPI
document does not offer, and which cannot express the nested array the endpoint actually takes. That is
a larger and riskier change than the divergence it removes. A caller who sends this media type gets a
400 either way, with the same envelope and the same `errors` map; what differs is one human-readable
message.

**User-visible consequence.** A form-encoded `PUT /api/bookmark/ordering` — which no shipped client
issues, `frontend/src/metabase/api/bookmark.ts` included — reports the `orderings` field as missing
rather than as the wrong type. Status, envelope and every non-message field are unaffected.

**How it is asserted.** `BookmarkDifferentialResponseTest.putOrderingDeviationsAreExactlyWhatParityRecords`
pins **both** sides of all three rows above — the two that differ and the control that does not — and
compares everything else for equality, so a leg that changes in either direction, including one that
"fixes" this without updating this document, fails here with the document cited. That factory previously carried the ten cases of §10.3 to §10.5; they are
gone from it because they are no longer deviations, and leaving them pinned as differences after closing
them would have been the worst of both.

---

### 10.12 Deviation G — a lost duplicate-create race answers 400 rather than 500

`POST /api/bookmark/{model}/{id}` probes for an existing row and then inserts
(`src/metabase/bookmarks/api.clj:55-58`), so two simultaneous requests from the same user for the same
item can both pass the probe; one INSERT wins and the other violates the table's
`(user_id, <item>_id)` unique constraint. `ExposedBookmarkRepository.create` translates exactly that
conflict into `BookmarkCreateOutcome.AlreadyExists`, so the losing caller receives the same
`400 "Bookmark already exists"` the sequential duplicate receives and exactly one row is committed. The
translation runs only after the failed transaction has rolled back, recognises the failure by SQLSTATE
class `23` — `23505` on H2 and PostgreSQL, `23000` on MySQL/MariaDB, never by constraint name, because
PostgreSQL reports `vendorCode=0` and every table's constraint is named differently — and re-probes in a
fresh transaction with the duplicate check's own predicate. A class-23 failure whose row is not there,
and any other failure, propagates unchanged; neither the pre-insert collection-content validation nor
the INSERT is repeated.

**This is a knowing, narrow departure from strict retained behaviour, not a parity claim.** The
retained implementation loses the same race: measured 2026-08-26 against `-Dmb.bookmarks.impl=clojure`
on PostgreSQL, its loser answered 500 in 9 of 10 concurrent rounds and 400 in 1, with exactly one row
each round; the ported leg before this fix answered 500 in 6 of 10. `src/metabase/bookmarks/api.clj` is
a reference file the plan forbids modifying (AAP §0.3.1), and the AAP's duplicate-create contract is
the 400 for all five targets with no exception for a concurrent arrival (§0.4.2, §0.9.1.1) — which is
also why QA finding F9-1 is recorded against AAP requirement 9. So the correction is made on the Kotlin
side, deliberately, and written down here rather than left to be discovered from a diff.

It is scoped to bookmark creation. `BookmarkOrderingRepository`'s deliberately non-atomic
two-transaction ordering replacement, and the 500 a duplicate ordering element produces (AAP §0.7.2,
and §10.6's envelope row above), are unchanged and asserted so — including, since §10.13, the
delete-first end state a refused replacement leaves behind.

Verified by `metabase.verification.BookmarkConcurrentCreateTest`'s 17 F9-1 cases on H2 and PostgreSQL
14.24: 10 concurrent rounds for each of the five targets, with the loser's status, body bytes and
`Content-Type` compared against that target's sequentially captured duplicate response; deterministic
forced races in both the competitor-commits and competitor-rolls-back directions; a live two-connection
probe recording the engine's own exception class and SQLSTATE; and the untranslated ordering violation
as narrowness evidence. The classifier's own matrix (`23505`, `23000`, `23503`, `23502`, `23514`
recognised; `42601`, `42S22`, `08006`, `40001`, `90131`, `HYT00`, blank and null not) is unit-asserted
in `BookmarkServiceTest`. Shown non-vacuous by running the same test file against a pristine clone of
the pre-fix tree: 10 of its then-17 cases failed there, each reporting a 500 loser. The class has
carried an eighteenth case since §10.13; it belongs to that section's finding rather than to this one,
and the two do not interact — it asserts committed `bookmark_ordering` state and touches no bookmark
table.

### 10.13 CLOSED — an over-wide ordering `item_id` preserved the caller's ordering (QA Issue 6), and the element cascade was declared twice (QA Issue 7)

Two findings against the `PUT /api/bookmark/ordering` path, closed together because both live on that
one request and neither changes a response.

**Issue 6 — the delete-first end state.** `PUT /ordering` with
`{"orderings":[{"type":"dashboard","item_id":9223372036854775807}]}` answered the same sanitized 500
on both legs, so the wire contract was never the defect. The database was.
`ExposedBookmarkOrderingRepository.replaceOrdering` narrowed the `user_id` **and every submitted
`item_id`** to `Int` before opening the delete's transaction, on the stated reasoning that a value too
wide for the `integer` column should fail "before anything has been written". For an unstorable
`item_id` that is the wrong end state: `ms/PositiveInt` is `pos-int?`
(`src/metabase/bookmarks/api.clj:19-23`), so the value passes validation and reaches the write path on
both implementations, and `save-ordering!` issues `t2/delete!` and then `t2/insert!` as two independent
statements with no surrounding transaction (`src/metabase/bookmarks/models/bookmark.clj:180-187`) — so
the retained leg **commits the delete** and then fails inside the driver, ending on zero ordering rows,
while the ported leg raised first and left the caller's previous ordering intact. QA measured both
legs: identical sanitized 500, `(0 rows)` retained against preserved rows ported.

The width check for `item_id` now runs **after** the delete has committed and **before** any `INSERT`
is issued. Three properties are deliberate and each is in the code's own comments. The `user_id`
narrowing stays before the delete, because the `WHERE user_id = ?` predicate needs it and the retained
delete would equally fail on an out-of-range `user_id` before writing anything — so that half was
already faithful. Raising rather than letting the driver raise also stays: an unchecked `toInt()` would
*wrap* a 33-bit id into a plausible-looking small one and store a row pointing at nothing, which is
strictly worse than any error, and the check still precedes every `INSERT` so no wrapped value can be
stored. And `IllegalArgumentException` is deliberately matched by no `@ExceptionHandler`, so it escapes
the module and reaches `RingEntryPoint.errorBoundary` exactly as before — the response QA measured as
already matching is untouched.

Everything else about the method is unchanged: two separately committed transactions and never one, the
`user_id`-only DELETE predicate, zero-based `ordering` from list position, no sort, dedupe, upsert,
`ON CONFLICT`, savepoint or lock, the empty-list case still issuing the DELETE and no `INSERT`, and
constraint violations still propagating untranslated.

Asserted by `metabase.verification.BookmarkConcurrentCreateTest.anOverWideOrderingItemIdStillCommitsTheDelete`,
against a live application database through the composed retained stack, because committed state is
the only thing that can see this. It seeds one ordering row through the endpoint itself and asserts
the row exists — without that the final "zero rows" is satisfied vacuously by a caller who had none —
then submits an element whose `type` differs from the seed's, so a collision on
`unique_bookmark_user_id_type_item_id` cannot be what fails it, then asserts the 500, the unchanged
`{message, error_id}` envelope, and zero remaining rows. Shown non-vacuous by restoring the pre-fix
source under the new test: it failed with `1 row(s) survived here`, and passes with
`ordering rows left: 0`. The case is deliberately **not** in `BookmarkDifferentialResponseTest`: that
harness's fixtures are rollback-only, so committed end state is invisible there, and on PostgreSQL the
retained leg's refused `INSERT` aborts the ambient transaction, which would fail a follow-up read for a
reason unrelated to the measurement. The retained end state is QA's captured baseline; what is asserted
here is that the ported implementation now reaches it.

**Issue 7 — the element cascade, declared once.** `web/dto/ReorderRequest.orderings` carried both a
container-level `@field:Valid` and the type-use `List<@Valid BookmarkOrderingDto>`, and Hibernate
Validator 9.1.0.Final reported the container form whenever it built the class's constraint metadata:
`HV000271: Using @Valid on a container (java.util.List) is deprecated. You should apply the annotation
on the type argument(s). Affected element: orderings`. QA saw it on a MySQL `PUT`; it is not
engine-specific and was present in the H2 `:bookmarks:test` output too.

The pair was not carelessness — it was documented, and the documented reason was correct: Kotlin emits
JVM type annotations only under `-Xemit-jvm-type-annotations`, and `javap -v` confirmed the field
carried `RuntimeVisibleAnnotations` for `NotNull` and `Valid` and **no** `RuntimeVisibleTypeAnnotations`
at all, so the type-use form was invisible to the validator and the container form was the declaration
that fired. The argument is now set for this module in `backend/bookmarks/build.gradle.kts`, and only
for this module: this annotation is the sole type-use annotation site in the whole `backend/` tree, so
the argument's blast radius is exactly that one line. `@field:Valid` is removed; `@field:NotNull` stays,
because a cascade over a `null` container traverses nothing.

Measured, in both directions. After the change `javap -v` shows `RuntimeVisibleAnnotations` carrying
`NotNull` alone and `RuntimeVisibleTypeAnnotations` carrying
`0: FIELD, location=[TYPE_ARGUMENT(0)] jakarta.validation.Valid`; the argument itself emits no compiler
warning; `HV000271` appears zero times across all five `:bookmarks:test` result files, where it
previously appeared once; and every behavioural cascade case passes unchanged with the same `errors` and
`specific-errors` bodies and no doubled entry — the indexed-path case, the twelve-row submitted-value
table (ten measured plus two renderer extensions), both fractional-`item_id` cases, the absent-key
control at all three levels, the missing-key case and the empty-list case. That the argument is load-bearing rather than cosmetic was measured by removing
it: four `BookmarkControllerTest` cases then fail, the structural guard plus three behavioural cascade
cases, so without it the cascade genuinely stops firing.

### 10.14 Deviation H — a non-finite numeric `item_id` is reported as `"Infinity"`, not `##Inf`

Found on 2026-08-27 while QA P5-1 was being closed, by extending the differential suite to the whole
exponent matrix rather than to the one form the finding named. It is the only row of that matrix the two
legs do not agree on, and it is a *diagnostic clause*, not a status or an envelope.

| Request body | Retained | Ported | Equal |
| --- | --- | --- | --- |
| `{"orderings":[{"type":"card","item_id":1e400}]}` | 400, `… received: ##Inf` | 400, `… received: "Infinity"` | status, both top-level keys, the whole `errors` map, `Content-Type` — everything except the `specific-errors` clause |
| `{"orderings":[{"type":"card","item_id":-1e400}]}` | 400, `… received: ##-Inf` | 400, `… received: "-Infinity"` | as above |
| `1e400` — the same value as the **whole body** (added 2026-08-28) | 400, `{"specific-errors":["invalid type, received: ##Inf"],"errors":{}}` | 400, `{"specific-errors":["invalid type, received: \"Infinity\""],"errors":{}}` | status, both top-level keys, the JSON **type** of both values — a top-level array and an empty object — the whole `errors` map, `Content-Type`; again everything except the clause |

**The third row was added while QA Issue 1 was being closed, and it is this deviation rather than that
finding.** §10.15's fix makes a top-level non-object body answer the root envelope on both legs, and
the retained clause for this one is `##Inf` while the ported clause is `"Infinity"` — the identical
substitution as the two rows above, one nesting level further out, arriving by the identical route and
for the identical reason. Nothing in §10.15 could have changed it and nothing in the module can: by the
time the module is handed the body it *is* the four-byte JSON string `"Infinity"`, indistinguishable
from a client that sent that string. It is recorded here rather than as a residual of §10.15 so the
reader who asks "what does the seam do to a non-finite number" finds one answer covering every
position it can appear in.

**Why it is not closable inside the module.** The host parses every request body before the route map
(`src/metabase/server/middleware/json.clj:93-103`), so `1e400` has already become a `Double` infinity by
the time compat sees it; compat re-encodes that value with the host's own encoder
(`src/metabase/util/json.clj:64-69`), and Cheshire writes a non-finite double as the JSON **string**
`"Infinity"` — standard JSON has no other legal spelling. The module is therefore handed a body that is
byte-identical to one from a client that literally sent `item_id: "Infinity"`, and **that** case is
measured identical on both legs today (`putOrderingAgreesOnEveryMeasuredIdenticalCase`, the
non-numeric-string row). Mapping the three strings back to numbers inside the module would close this row
and break that one. The alternative — teaching the seam to emit and accept bare `Infinity` — means
non-standard JSON between compat and the module plus `ALLOW_NON_NUMERIC_NUMBERS` on the module's parser,
which widens what the module accepts in every position to fix a clause no client can observe.

**So both sides are pinned rather than left to drift.** `putOrderingDeviationsAreExactlyWhatParityRecords`
asserts each leg's exact body for all three bodies, so the day either side changes, the pin fails and
this entry is what the failure points at. The seven accepted forms and the other four rejected forms of
the same matrix are equal and are asserted by equality, not pinned.

### 10.15 CLOSED 2026-08-28 — a top-level non-object `PUT /ordering` body reported an absent `orderings` key (QA Issue 1)

The one **open** wire divergence this section carried without recording it, raised by QA as Issue 1
(MEDIUM, blocking) and closed the same day. It is the only entry here whose closure changes the JSON
**type** of a top-level value in a response body.

**What was measured before.** Both legs, composed identically by §9.3's harness, on PostgreSQL, and
independently against two running instances (`http://localhost:3151` with
`-Dmb.bookmarks.impl=clojure`, `http://localhost:3150` for the port) over twenty-two `PUT /ordering`
bodies. Eighteen diverged. One row stands for all eighteen:

| | Retained | Ported, before |
| --- | --- | --- |
| Body | `[{"type":"card","item_id":1}]` | the same |
| Status | 400 | 400 |
| `specific-errors` | `["invalid type, received: [{:type \"card\", :item_id 1}]"]` — a top-level **array** of message strings | `{"orderings":["missing required key, received: nil"]}` — a **map** keyed by `orderings` |
| `errors` | `{}` — an **empty object** | `{"orderings":"sequence of map where {…}"}` — the describe string |

So the two legs disagreed about the JSON type of both top-level values, about the message, and about
which key the failure belonged to — while agreeing on the status, which is why nothing that asserted
only statuses had ever caught it. AAP §0.10.2 compares `message`, `errors` and `specific-errors`
exactly and compares the JSON type of every value by direct equality, so this was a parity failure on
three counts.

**Why the retained leg answers that.** `defendpoint`'s body arm is `(let [params (or params {})] …)`
followed by validation against `[:map [:orderings BookmarkOrderings]]`
(`src/metabase/api/macros.clj:399-425`, `src/metabase/bookmarks/api.clj:84-85`). A body that decoded
successfully and is not a map survives the `or`, so the map schema refuses the **whole value**: the
failing path is empty, and at an empty path `me/humanize` with `{:wrap mu/humanize-include-value}`
returns a top-level vector of message strings rather than a map keyed by anything, while
`invalid-params-errors` reduces over that same empty path — `(get-in m ())` returns `m`, the guard
passes, nothing is inserted — and leaves `errors` as the `{}` it started from
(`src/metabase/api/macros.clj:379-398`). The clause is `mu/humanize-include-value`'s ordinary
`", received: " <pr-str value>` (`src/metabase/util/malli.cljc:23-27`).

**Why the ported leg answered the other thing.** A fall-through, not a wrong rule. Jackson raises its
`MismatchedInputException` at the **root** for such a body, so the exception's reference chain is
empty; `BookmarkValidationErrors.jacksonCauseOf` requires a non-empty path and answered `null`; and the
`cause == null || segments == null` arm dropped into `missingOrderingsFailure()`, which is the correct
answer for an absent body and the wrong one for a present body that is not a map.

**What closed it.** `BookmarkValidationErrors.rootRefusalOf(JsonNode?)` in
`web/BookmarkExceptionHandler.kt`, consulted **before** `jacksonCauseOf` rather than after it. The
retained pipeline's decision reads the decoded body and nothing else, so the port's does too — which
also means the fix does not rest on Jackson continuing to attribute this failure to an empty path. The
`specific-errors` value acquired a type, `BookmarkSpecificErrors`, with exactly two implementations:
`ByPath` carrying the existing map, `AtRoot` carrying the root-level list. `validationBody` serializes
whichever the exception carries and chooses between them nowhere, `exceptionFor` remains the single
funnel for the by-path shape, and both implementations copy defensively and expose an unmodifiable
view as the two maps always did. The frozen key order — `specific-errors` then `errors` — is untouched,
and no other arm of the handler changed: the bean-validation arm, the route-parameter arms, the
404/403/duplicate/content paths and the 204 all behave exactly as they did.

**The rule, stated once, because two of its inputs are a trap.** Which of three answers a body gets is
decided by the body alone:

| Decoded body | Retained answer | Why |
| --- | --- | --- |
| a JSON object | by-path envelope, unchanged | the schema descends into it |
| JSON `null`, JSON `false` | the **absent-key** envelope, byte-identical to `{}` | both are **falsey in Clojure**, so `(or params {})` substitutes `{}` |
| anything else that decoded — any array, any number **including `0`**, any string **including `""`**, `true` | the root envelope above | truthy in Clojure, so the value survives `or` and the map schema refuses it whole |

**JSON `false` is the trap.** It looks like every other top-level scalar and behaves like `null`, while
`0` and `""` look falsey to anyone reading Kotlin and are truthy in Clojure. Measured on both legs:
`null` and `false` identical to `{}`; `0` and `""` root refusals on the retained leg. A fix that
treated every non-object body as a root refusal would have satisfied every divergent row and broken the
two that were already correct, so `null` and `false` are asserted as **controls**, in
`BookmarkControllerTest.aFalseyOrObjectBodyKeepsTheMissingRequiredKeyEnvelope` and as differential
rows, alongside the object row that holds the by-path projection in place for the whole endpoint.

**What it is now.** Twenty shapes of this family were measured on both legs. **Fifteen** were closed by
THIS entry and are asserted as full-response **equality** in
`putOrderingAgreesOnEveryMeasuredIdenticalCase` — an array of one
ordering object, an array of two, a nested array, an empty array, `[1,2]`, `[null]`, an array of an
object whose key is not a readable keyword, `42`, `0`, `-3`, `1.5`, an integer beyond `Long`, `true`,
`false` and `null` — so the comparison holds the status, the complete key set, the JSON type of every
value, and both values themselves. Thirteen of the fifteen diverged before the fix; `false` and `null`
are the two controls. **Four more joined them the same day**, from §10.16: the top-level JSON strings,
whose cause was the seam rather than this module, so they are equality rows of the same factory and
nineteen of the twenty shapes now compare whole. The retained renderings the ported leg now reproduces, each measured rather than
derived: `[]` → `[]`; `[{"type":"card","item_id":1}]` → `[{:type "card", :item_id 1}]`; two elements →
`[{:type "card", :item_id 1} {:type "dashboard", :item_id 2}]`, SPACE-separated with no comma between
elements and `, ` between a map's entries; `[[…]]` → `[[…]]`; `[1,2]` → `[1 2]`; `[null]` → `[nil]`;
`[{"a b":1,"z":[true,null,2.5]}]` → `[{:a b 1, :z [true nil 2.5]}]`; `42`, `0`, `-3`, `1.5` and
`99999999999999999999` verbatim; `true` → `true`.

**The twentieth is the top-level `1e400` of §10.14**, which is pinned rather than compared and is
accepted there: the host's own encoder spells a non-finite `Double` as the JSON string `"Infinity"`, so
the module cannot tell it from a client that sent that text. Until the seam fix of §10.16 the four
top-level JSON strings — `"str"`, `""`, one carrying quotes, a backslash and a tab, and one carrying a
BMP character and an astral surrogate pair — sat beside it as pins for a reason of the same kind but a
different cause, which is why this entry was written with five outstanding rather than one. The module
renders all five correctly, which
`BookmarkControllerTest.aTopLevelNonObjectBodyIsRefusedAtTheRoot` asserts on the string forms, including
that `pr-str` escapes `"`, `\` and a tab and emits non-ASCII as is — and for the four strings the seam
now asks it, which is exactly what §10.16 changed.

**Shown non-vacuous by perturbation in production code, not by inspection.**
`refusedWholeByRetainedSchema`'s boolean arm was changed from `node.booleanValue()` to `true` — the
plausible wrong rule, treating `false` as a root refusal because it is a non-object body — and both
suites were re-run:

- `:bookmarks:test`: **354 tests, 1 failed** —
  `failure: a null, false or object body keeps the missing-required-key envelope`, reporting
  `'specific-errors' must be a JSON object, found ArrayList ([invalid type, received: false])`.
- the §9.3 harness: **183 tests, 1 failed** — `a top-level boolean false, which Clojure reads as
  falsey`, naming both divergent fields: `body.errors: keys present only in the retained response:
  [orderings]` and `body.specific-errors: retained is OBJECT …, ported is ARRAY ["invalid type,
  received: false"]`.

Exactly one case failed in each, the `null` and object rows and all fourteen other equality rows staying
green — which is what shows the two controls are load-bearing individually rather than as a pair, and
that the rest of the family does not depend on the boolean arm. Reverted to a byte-identical file,
`sha256` `20b393a9…2958ab2` before and after.

The first full differential run of the new rows failed exactly three cases and no others, which is the
other half of the same evidence — though the three were not all discoveries, and the difference is
worth stating:

- **The two string rows were found by the run and by nothing else.** Nothing in this module, in
  §10.14 or in the twenty-two measured bodies predicted them; they are §10.16, and the run is the only
  reason that entry exists.
- **The root `1e400` row was predicted before the run and confirmed by it.** §10.14 already recorded
  that compat re-encodes a host-decoded non-finite double as the JSON string `"Infinity"`, so the row
  was expected to fail as an equality case and was written as one deliberately, to see whether the
  seam behaved at the root as it does one level in. It did, and the row moved to §10.14 rather than
  becoming a new entry. Its first failure was additionally reported against the wrong JSON path — the
  pin helper addresses a clause inside `specific-errors` by key, and at the root there is no key — so
  that one run showed both the real divergence and a defect in the assertion written for it; the
  pinning it now uses addresses the root value whole.

A suite that could not fail would have reported none of the three.

### 10.16 CLOSED 2026-08-28 — a top-level JSON string `PUT /ordering` body lost its quotes at the seam (QA Issue 1, residual)

The residual half of QA Issue 1, and the only entry in this section whose fix is in
`backend/clojure-compat` rather than in this module. It was recorded as **Deviation I — OPEN** for the
few hours between §10.15's closure and this one, because the change it needed was outside the file set
that closure was permitted to write; it is closed now, and the letter **I** is retired to this record
the same way B, C and D were retired to §10.3 to §10.5.

**What was measured before.** Both legs, on PostgreSQL: independently against two running instances
(`http://localhost:3151` with `-Dmb.bookmarks.impl=clojure`, `http://localhost:3150` for the port)
and inside §9.3's harness, which composes both stacks in one JVM over the shaded artifact. Both legs
answered **400** throughout; the divergence was the envelope, and it was the same divergence for all
four bodies.

| Body | Retained | Ported, before |
| --- | --- | --- |
| `"str"` | `{"specific-errors":["invalid type, received: \"str\""],"errors":{}}` | `{"specific-errors":{"orderings":["missing required key, received: nil"]},"errors":{"orderings":"sequence of map where {…}"}}` |
| `""` | `{"specific-errors":["invalid type, received: \"\""],"errors":{}}` | as above |
| `"with \"quotes\" and \\ backslash and \ttab"` | root envelope, clause `invalid type, received: "with \"quotes\" and \\ backslash and \ttab"` | as above |
| `"unicode: h\u00e9llo \ud83d\ude00"` | root envelope, clause `invalid type, received: "unicode: héllo 😀"` | as above |

The retained answer is §10.15's root envelope, which the ported leg already produced for every other
top-level non-object body — so the two legs disagreed about the JSON **type** of both top-level values
for these four inputs and for no others.

**Why the ported leg answered the other thing, and why no module change could have fixed it.**
`wrap-json-body` decodes the request body before the route map
(`src/metabase/server/middleware/json.clj:93-103`), so a top-level `"str"` is already a
`java.lang.String` when compat sees it, and `metabase.compat.RingTypes.requestBody` forwarded a
`String` `:body` as its **raw characters**:

```kotlin
is String -> ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8))
else      -> ByteArrayInputStream(reEncodedBody(raw))
```

Every other decoded type reached the `else` arm and was re-encoded as the JSON value it had become,
which is exactly why §10.15's array, number and boolean rows were equal and these four were not. The
module was handed `str` — three bytes, unparseable as JSON — so the binder refused it and no submitted
document could be read for it; and `""` arrived as **zero bytes**, indistinguishable from a request
with no entity at all, which must keep the absent-key answer (§10.11 depends on that). The client's
value was destroyed before the module could see it, so nothing inside `backend/bookmarks` could have
recovered it.

**What closed it.** `requestBody` now DISCRIMINATES instead of assuming, and it discriminates the way
the host itself does. `parse-json-or-exc` replaces `:body` with the decoded value only when a body is
present *and* `(get headers "content-type")` matches `^application/(.+?\+)?json`, and otherwise leaves
`:body` exactly as the container supplied it (`src/metabase/server/middleware/json.clj:93-103`, the
condition at `:94-96`). So the seam applies the same test to the same value, in a new private
`RingTypes.carriesJsonMediaType`:

- **Under a media type the host decodes**, a `String` `:body` can only be a decoded document whose top
  level is a JSON string, so it goes through the existing `reEncodedBody` path and the module receives
  `"str"` and `""` as the JSON strings they are — two bytes for the empty one, not zero.
- **Under any other media type, or none**, the raw characters are forwarded exactly as before. That arm
  is unreachable on a real request — the container's `InputStream` survives when the middleware decodes
  nothing — and it is the documented affordance for a request map composed by hand, which is what keeps
  §10.6's refused-media-type rows and §10.11's form-encoded body behaving as they were measured.

Deleting the `String` arm outright would have closed the same four bodies and also re-encoded a raw
`String` entity under a non-JSON content type, which is a behaviour change nothing asked for; mirroring
the middleware's discriminator keeps ONE rule in two places instead of two rules. Its case sensitivity
is inherited rather than chosen: `re-find` is case-sensitive, so a media type the host declines is one
the seam declines. Measured on the retained leg with the body `"str"`, which is why the seam does not
"improve" on it — `application/json`, `application/json; charset=utf-8`, `application/vnd.api+json`,
`Application/JSON` and `APPLICATION/JSON` are all decoded (the last two because the container
canonicalises that well-known field value before Ring builds the header map, so what the middleware
reads is already lower case), while `text/plain`, `application/x-www-form-urlencoded`,
`Application/Vnd.Api+Json` and `APPLICATION/VND.API+JSON` are not. Nothing in the module changed:
`BookmarkControllerTest.aTopLevelNonObjectBodyIsRefusedAtTheRoot` already dispatched the quoted forms
through the production route and asserted the retained envelope for them, which is why this was a
test relocation rather than new module work.

**What it is now.** All four bodies are **equality** rows of
`putOrderingAgreesOnEveryMeasuredIdenticalCase`, alongside the fifteen of §10.15 — so the comparison
holds the status, the complete key set, the JSON type of every value and both values themselves on two
composed stacks, and the pinning factory that asserted the difference is gone rather than left green
next to the fix. Measured: 183 differential cases, 0 failures, the four rows reported under *"every
measured validation body, compared by equality"*. The seam's own contract is asserted in
`clojure-compat`'s `RingEntryPointTest`, which grew thirteen `String`-arm cases — four re-encoded forms
(plain, empty, every character `pr-str` escapes, non-ASCII plus an astral pair, each built with the
host's own decoder and round-tripped back through it), four media types the host decodes
(`application/json`, the parameterised form and two `+json` suffixes), four it does not (including the
two mixed-case spellings that are the case-sensitivity control) and the absent-header case — plus four
that hold an `InputStream` and a `byte[]` unaffected by the media type. 141 tests there, 0 failures.

**Shown non-vacuous by perturbation in production code, not by inspection.** The discriminator was
inverted — `if (!carriesJsonMediaType(headers))`, the plausible wrong rule — and both suites re-run:

- `:clojure-compat:test --tests '*RingEntryPointTest*'`: **141 tests, 13 failed** — exactly the
  thirteen `String`-arm cases and nothing else, reporting `expected: <"str"> but was: <str>` on the
  re-encoded rows and `expected: <str> but was: <"str">` on the raw ones. The four `InputStream` and
  `byte[]` cases stayed green, which is what shows those arms do not depend on the media type.
- the §9.3 harness: **183 tests, 4 failed** — exactly the four rows above, each reproducing QA Issue 1
  verbatim: `body.specific-errors: retained is ARRAY ["invalid type, received: \"str\""], ported is
  OBJECT {"orderings" ["missing required key, received: nil"]}` and `body.errors: keys present only in
  the ported response: [orderings]`.

Reverted to a byte-identical file, `sha256` `6df081ab…5ae5f528` before and after, and both suites re-run
green.

**One shape of this family is still not equal, and it is not this entry.** A top-level `1e400` is
`##Inf` on the retained leg and `"Infinity"` on the ported side. That is §10.14 — Deviation H, one
nesting level out — for the reason given there: the host's own encoder spells a non-finite `Double` as
the JSON string `"Infinity"`, and by then the module cannot tell it from a client that literally sent
that text. It is accepted rather than closed, and this fix neither helps nor harms it: a decoded
`1e400` is a `Double`, so it takes the unchanged `else` arm. Its pin still passes.

### 10.17 Deviation J — an ordering list of 16,384 or more distinct orderings succeeds where the retained leg fails

QA Issue 2 (LOW, non-blocking), raised 2026-08-28 and accepted rather than changed. Like §10.12 this is
a deliberate correction *away* from a retained failure, and the two are the only entries of that kind
here.

`BookmarkOrderingRepository` writes the replacement list in chunks of at most
`ORDERING_INSERT_MAX_ROWS_PER_STATEMENT = 15_000` rows, four bound parameters each, so no single
statement carries more than 60,000 parameters. The retained `save-ordering!` issues one `t2/insert!`
(`src/metabase/bookmarks/models/bookmark.clj:180-187`), so at four parameters per row it crosses the
PostgreSQL wire protocol's 65,535-parameter ceiling and the driver refuses the statement.

Measured on PostgreSQL, both legs, same fixture and same user — the bracket rather than one point,
because a limit stated without its boundary is a guess:

| Distinct orderings | Retained | Ported |
| --- | --- | --- |
| 16,383 (65,532 parameters) | 204, 16,383 rows committed | 204, 16,383 rows committed — **identical** |
| 16,384 | **500**, 0 rows committed, driver diagnostic `Given query has 133,332 parameters` | 204, 16,384 rows committed |

The retained 500 is a sanitized 500 and it commits nothing on the insert side, so the caller's ordering
is left in the delete-first end state §10.13 records.

**Why it is accepted and not matched.** Matching it would mean capping the list, or removing the
chunking, to reproduce a driver failure at a size the AAP never specifies — deliberately breaking a
path that works, at an input no client in this product sends, to reproduce an error message. QA's own
recommendation was to accept and document it and explicitly not to cap the list. Nothing about the
frozen wire contract is at stake: every status, body and header this endpoint produces for a list the
retained leg can write is unchanged, and the divergence exists only where the retained leg produces no
body at all.

**AAP §0.7.2's ordering contract is untouched.** The replacement is still **two separately committed
transactions** — the delete commits, then the insert commits — so a failed insert still leaves the
delete committed exactly as the retained implementation does. Every chunk executes inside the second
transaction, so the chunking changes the number of statements and nothing about the number of commits,
and `ordering` positions continue across chunk boundaries rather than restarting. `PUT /ordering` is
still not atomic and this entry does not make it so.

`BookmarkOrderingRepository` carries a comment pointing here, so a later reader who finds the chunk
constant is not left to infer why it exists.

## 11. Porting and verification are different things

AAP §0.9.1.2: *"Re-running the Clojure suite is verification, not porting. Both are required and
they answer different questions."* This document is the record of the porting half; it would be
incomplete without saying what the other half is, because a reader who sees only the mapping table
may reasonably conclude that a green `:bookmarks:test` settles the gate. It does not.

### 11.1 The differential run — does the new implementation agree with the old one?

All 34 API assertions in `test/metabase/bookmarks/api_test.clj` are executed through
`mt/user-http-request` **twice inside one CI job**: once against the Kotlin implementation, and once
with `-Dmb.bookmarks.impl=clojure`, which points the `"/bookmark"` route back at
`metabase.bookmarks.api`. Both legs run unmodified assertions against a live application database,
through the real session middleware and the real `+auth` wrapper.

What it answers: *do the retained suite's own assertions pass against the new implementation?* The
retained assertions are the question here, which is why the leg that answers it has to be the retained
suite rather than anything written for the port.

It is no longer the only instrument that runs both implementations. `BookmarkDifferentialResponseTest`
(§9.3) runs them **in the same JVM, in the same test method**, and compares whole responses field by
field — which the CI differential run structurally cannot do, because its two legs are two separate
executions of a suite whose assertions each check one implementation at a time. The three instruments
answer three different questions and the table in §11.2 sets them side by side.

Two useful properties of running it as one job rather than two:

- **It doubles as the rollback verification.** The `-Dmb.bookmarks.impl=clojure` leg is the rollback
  switch (AAP §0.9.1.3) exercised on every build, so the retention claim is tested rather than
  assumed. Its 34 assertions passing is what shows the property still selects the retained handlers.
- **No principal and no state is handed between jobs.** Both legs execute on the calling thread
  under one set of Clojure bindings, so nothing is reconstructed from a user id (AAP §0.7.3), and
  each mutating scenario gets its own fixture per leg (§9.2).

### 11.2 The Kotlin suite — does the new code have the coverage?

The 36 rows of §4 and §5 give every assertion in the retained suite an **executable home inside the
new code**, so the behaviour is defended by tests that live with the implementation and fail on the
change that broke it, rather than only by a comparison that needs the old implementation to be
present. That is what makes the port maintainable after the pilot: the differential run is a
transitional instrument and the retained Clojure implementation is eventually removable; the Kotlin
suite is not.

Both are required. Neither is sufficient:

| | CI differential run (§11.1) | In-JVM harness (§9.3) | Kotlin unit suite (§11.2) |
| --- | --- | --- | --- |
| Question answered | do the retained suite's assertions pass against the new code? | do the two implementations return the same response? | does the new code have the coverage? |
| Runs the Clojure implementation | yes, as one of its two legs | yes, as one of its two legs, in the same JVM and the same method | no |
| Runs against a live database | yes | yes | only under `:module-verification:test` |
| Compares the two legs' responses to each other | no — each leg asserts against the suite's own expectations | yes, field by field, under the three treatments of §9.2 | no |
| Survives removal of the retained code | no | no | yes |
| Localizes a failure | to an assertion in the retained suite | to a named scenario and the field that diverged | to a unit |

### 11.3 A mapped row is not a satisfied row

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

## 12. How to audit this document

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
