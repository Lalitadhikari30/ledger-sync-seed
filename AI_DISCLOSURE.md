# AI Disclosure

### Tools Used and For What
- **Google Antigravity** (agentic coding assistant) for scaffolding `DynamoDocumentStore`, SPI wiring, JUnit test boilerplate, `CorpusFuzzTest`, documentation drafts, and iterating on the 9 follow-up fixes plus the CI workflow.
- My role was deciding constraints, reviewing diffs and test results, catching mismatches between the code and the assignment prompt, enabling and checking GitHub Actions CI on my fork, and verifying totals against `fixtures/corpus-a-totals.json`.

---

### Where AI Got Things Wrong (Concrete Cases)

#### 1. DynamoDB strips trailing zeros from numbers (`9ba49b4`)
- **What AI wrote**: In `DynamoDocumentStore.java`, `fromDynamoItem` and `queryCategoryTotalsWithMetrics` read monetary values directly as:
  ```java
  BigDecimal amt = new BigDecimal(item.get("amount").n());
  BigDecimal amt = new BigDecimal(item.get("total_amount").n());
  ```
- **Why it broke**: DynamoDB normalizes numeric attributes and drops trailing zeros, so `"100.00"` comes back as `"100"` and `"2499.50"` comes back as `"2499.5"`. `NormalizedTxn` rejects any `BigDecimal` whose scale is not `2`, so CI run #1 failed in `DynamoDocumentStoreIT` line 68 with `IllegalArgumentException`. Local tests had missed it because `InMemoryDocumentStore` keeps Java `BigDecimal` objects with their original scale, and `DynamoDocumentStoreIT` was skipped locally without Docker.
- **How it was fixed**: Added a failing unit test in `DynamoPaginationTest` stubbing `"100"`, `"2499.5"`, and `"2599.5"`, then restored scale on read without touching `NormalizedTxn`:
  ```java
  BigDecimal amt = new BigDecimal(item.get("amount").n()).setScale(2, RoundingMode.UNNECESSARY);
  BigDecimal amt = new BigDecimal(item.get("total_amount").n()).setScale(2, RoundingMode.UNNECESSARY);
  ```
  Also added `testLogging { exceptionFormat = 'full' }` in `build.gradle` so CI prints full failure messages. CI run #2 (`9ba49b4`) then passed `DynamoDocumentStoreIT` and the 100k benchmark.

#### 2. `ConsistencyChecker` pointer repair via `writeTxn`
- **What AI first wrote**: To repair a `MISSING_POINTER` discrepancy, `ConsistencyChecker` called `docStore.writeTxn(txn)` assuming it would recreate the missing pointer.
- **Why it broke**: When the transaction item already existed in the store, `writeTxn` ran the duplicate-merge path and checked `if (existingMsgs.add(mid))`. Since `mid` was already in `source_message_ids`, that returned `false`, so the missing pointer was never rewritten.
- **How it was fixed**: Added an explicit `DocumentStore.writePointer(messageId, txn)` method that writes `pk = MSG#{id}, sk = TXN` directly, regardless of the transaction's existing message ID set.

#### 3. H2 compatibility on frozen `V1__initial.sql`
- **What AI first wrote**: A plain `jdbc:h2:<path>` URL, which failed on `id IDENTITY PRIMARY KEY` in the frozen `V1__initial.sql` under H2 2.2.
- **How it was fixed**: Added `;MODE=LEGACY` to the JDBC URL in `SqlLedgerStore` so `V1__initial.sql` runs unmodified.

#### 4. Shortcuts that had to be removed later
Earlier drafts included several shortcuts that did not hold up under review: silent in-memory fallback in `backfill`/`check-consistency`, implicit loading of `fixtures/corpus-a-totals.json` in `report`, hardcoded `3310`/`4821`/`9075`/`7500` literals, formula-estimated benchmark counts instead of real `ScannedCount`/`Count`, a keyword check (`WATER`/`TEA`/`CHAI`) in `BackfillService`, and re-anchoring `ledger_closing_balance` in `Reports.reconciliation`. All of those were replaced with failing-test-first fixes in commits `3a986bf..36afa54`.
