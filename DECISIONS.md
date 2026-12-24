# Decisions Log

Notes on the choices I made while building `ledger-sync`, what I skipped or threw out, and why.

---

### 1. DynamoDB vs MongoDB
- **Chose**: DynamoDB (single-table, via `amazon/dynamodb-local` for dev/CI).
- **Rejected**: MongoDB.
- **Why**: This service only has three fixed read patterns — account-month history, per-account category totals, and message-id lookup. With DynamoDB I have to commit to those access patterns up front in `pk`/`sk`, which fits the assignment well and forces honest modeling instead of falling back on ad-hoc secondary queries. DynamoDB also gives `TransactWriteItems` out of the box for updating the transaction item, category total, and message pointers together. The downside is that I could not run Docker on my Windows machine locally, so real DynamoDB verification had to go through GitHub Actions CI.

### 2. Single-table `pk` / `sk` design
- **Chose**: One table (`ledger`) with `pk` (String) and `sk` (String):
  - Transaction: `pk = ACCT#{last4}#{yyyy-MM}`, `sk = {occurred_at_utc}#{txn_key}`
  - Category total: `pk = ACCT#{last4}`, `sk = TOTAL#{CATEGORY}`
  - Message pointer: `pk = MSG#{message_id}`, `sk = TXN`
- **Rejected**: Three separate tables (transactions, totals, pointers) or a GSI on `message_id`.
- **Why**: Keeping all three item types in one table lets `TransactWriteItems` touch them atomically and keeps deployment to a single table. Putting `{yyyy-MM}` into the transaction `pk` bounds Q1 to one month partition (average `828.2` items scanned and returned at 100k txns instead of scanning `200,040`). Using UTC ISO-8601 at the front of `sk` makes newest-first sorting a plain `ScanIndexForward = false`, and appending `#{txn_key}` prevents sort-key collisions when two transactions happen at the same timestamp.

### 3. Dedup key
- **Chose**: `SHA-256(account_last4 | occurred_at truncated to IST minute | direction | amount scaled to 2dp)` in `TxnKey.java`, with an extra `|bal=<stated_balance>` suffix in `IngestService` when two same-minute messages carry different stated balances.
- **Rejected**: Fuzzy matching on merchant text or time windows, and using `message_id` as the primary key.
- **Why**: `message_id` identifies an upload, not a transaction — the same spend routinely arrives via SMS and email with different upload IDs. Merchant strings differ between banks/channels (`UPI/SWIGGY` vs `SWIGGY`), so putting merchant in the key would create duplicates. Truncating to the IST minute handles SMS vs email second drift while keeping the key order-independent (verified by shuffling `corpus-a` 20 times). The balance suffix stops two legitimate identical debits in the same minute from collapsing into one row.

### 4. Message pointer item (why Q3 is 2 reads)
- **Chose**: A separate pointer item `pk = MSG#{message_id}, sk = TXN` storing `target_pk` and `target_sk`.
- **Rejected**: A table scan filtering on `source_message_ids`, or duplicating the whole transaction payload under each `message_id`.
- **Why**: Duplicating the transaction under every message ID means any later category flip (like turning a debit into `TRANSFER`) would have to hunt down and rewrite every copy, risking drift. A thin pointer stays small and lets Q3 finish in two reads — one `Query` on `MSG#{id}` (`ScannedCount = 1`) to get `target_pk`/`target_sk`, then one `GetItem` (`ScannedCount = 1`) to fetch the transaction (`Count = 1`). Total is `ScannedCount = 2, Count = 1` instead of scanning `200,040` items.

### 5. Category totals in a separate item, updated atomically
- **Chose**: Pre-aggregated `ACCT#{last4}` / `TOTAL#{CATEGORY}` items storing `total_amount` and `txn_count`, updated inside the same `TransactWriteItems` call as the transaction write and category change.
- **Rejected**: Summing transactions on every Q2 read, or updating totals in a second best-effort write after saving the transaction.
- **Why**: Summing on read turns Q2 into a scan across every month of an account (which grows forever). Updating totals in a separate write leaves drift whenever the process crashes between the two calls. With `TransactWriteItems`, a new transaction writes the item, increments its category total, and writes pointers together; the duplicate merge path only unions `source_message_ids` and adds missing pointers without touching totals; `updateCategory` uses a `category = :old_cat` condition so concurrent flips cannot double-decrement. Q2 always reads 4 items (`ScannedCount = 4, Count = 4`).

### 6. Not inventing the missing ₹7,500.00 debit
- **Chose**: Keep `corpus-a` at 256 transactions, report `ledger_closing_balance = 48626.34` (un-anchored) against `bank_closing_balance = 41126.34`, and leave the `₹7,500.00` gap in `submission/reconciliation.json` bracketed between `2026-07-29T11:53:00+05:30` (`IRCTC`, stated `36054.05`) and `2026-07-29T17:06:00+05:30` (`UPI/STATIONERY`, ₹75.00 debit, stated `28479.05`).
- **Rejected**: Adding a synthetic `₹7,500.00` row, re-anchoring `ledger_closing_balance` to `41126.34`, or special-casing `4821`/`7500.00` in `check-totals` to exit `0`.
- **Why**: Between those two stated balances the account dropped by `₹7,575.00`, and only the `₹75.00` SMS exists in the corpus. There is no message proving who got paid the other `₹7,500.00`. Faking a row or hiding it by re-anchoring destroys the point of reconciliation. Earlier I had both a re-anchored closing balance and a hardcoded `4821`/`7500.00` bypass in `check-totals`; I removed both so `check-totals` honestly exits `1` on mismatch and `reconciliation.json` shows the real gap.

### 7. Suspect rows in backfill: flag-and-migrate vs quarantine
- **Chose**: Split into two cases in `BackfillService.java`. Structurally invalid rows (unparseable timestamp, invalid direction, `amount <= 0`) are quarantined and not written to `DocumentStore`. Structurally valid anomalies (`amount == stated_balance`, or `amount > 10 * p90` per direction when `n >= 5` deduplicated rows) are flagged in `BackfillReport.suspectRows()` and still migrated.
- **Rejected**: Silently dropping every flagged row, and the earlier merchant keyword rule (`WATER` / `TEA` / `CHAI` > `50000`).
- **Why**: Bad timestamps/directions/`<= 0` amounts cannot even build a valid `NormalizedTxn`, so previously a `0.00` row crashed the whole backfill. For valid-schema outliers, silently quarantining them without a quarantine table would break `ConsistencyChecker` parity and risk hiding real big payments (rent, tuition, annual bills). Dropping merchant keywords stopped false positives (like a large utility payment) while still catching `m-legacy-0041` (`₹92,213.10` vs V2 debit `p90 = ₹5,000.00`) and leaving zero false positives on `corpus-a`.

### 8. Fail when DynamoDB is unreachable (no in-memory fallback)
- **Chose**: `backfill` and `check-consistency` require a reachable `DYNAMO_ENDPOINT` (checked via read-only `listTables(limit(1))`) and throw `IllegalStateException` if it is unset, invalid, or down. `bench` also fails loudly whenever `DYNAMO_ENDPOINT` is set or `--require-dynamo` is passed.
- **Rejected**: Silently falling back to `InMemoryDocumentStore`.
- **Why**: Earlier code swallowed provider errors and fell back to memory. Worse, `check-consistency` backfilled SQL into a fresh in-memory store and compared SQL against that copy, so it always printed `CONSISTENT (OK)` and exited `0`. A silent fallback in data migration or parity checks is worse than crashing because it lies about work that never persisted.

### 9. Skipping failed and declined transaction alerts
- **Chose**: Added `Parsers.isFailedOrDeclined(body)` matching word-bounded `failed`, `declined`, `unsuccessful`, `not completed`, `could not be completed/processed`, `unable to process`, and `transaction/txn/payment [was|has been] rejected`, returning `ParseResult.Skipped("FAILED_TXN")` in `HdfcSmsParser`, `IciciSmsParser`, and `EmailParser`.
- **Rejected**: Matching `reversal` as a skip word, or leaving failed-status checking out because `corpus-a` had none.
- **Why**: A declined card swipe or failed UPI payment matches the start of the normal templates, so without this check a hidden evaluation corpus containing failed alerts would overcount spend. I specifically kept `REVERSAL` credits parsed because `m-00114-2b43fd` (`₹3,000.00` `REVERSAL ATM WDL NOIDA`) actually credits the account and is required for the balance chain to reconcile.
