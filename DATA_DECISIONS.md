# Data Decisions & Domain Modeling

Choices forced by `corpus-a` and `V2__seed.sql` that the prompt did not spell out.

---

### 1. Credit Card Accounts Excluded From Balance Chains (Derived From Data)
- **What the data showed**: Account `3310` has 20 HDFC card transactions totaling `₹23,941.15` in spend and `0` micro transactions. Card SMS alerts quote `Avl Limit`, not `Avl Bal`.
- **What I chose**: Keep `3310` in `ledger.json` and `summary.json`, but exclude card accounts from transfer pairing, `MICRO` classification, and opening/closing balance chaining. Initially `"3310"` was hardcoded in several places; I changed that so card accounts are derived from `is_card` / `balance_kind = 'LIMIT'` in the store.
- **With more time**: Track credit card billing cycles separately (statement balance, due date, bill payment linking to the savings account debit that pays the card).

---

### 2. The Missing `₹7,500.00` Debit on Account `4821`
- **What the data showed**: `4821` produces `256` total corpus transactions instead of `257` expected, and spend is `₹79,568.38` instead of `₹87,068.38`. Account `9075` matches every figure in `fixtures/corpus-a-totals.json` to the paisa.
  - At `2026-07-29T11:53:00+05:30` (`IRCTC`), stated balance is `₹36,054.05`.
  - At `2026-07-29T17:06:00+05:30` (`UPI/STATIONERY`, `₹75.00` debit), stated balance is `₹28,479.05`.
  - Total balance drop is `₹7,575.00`, leaving `₹7,500.00` unexplained.
- **What I chose**: Do not fabricate a row and do not re-anchor `ledger_closing_balance` to hide it. `submission/reconciliation.json` reports `opening_balance: "48211.40"`, `ledger_closing_balance: "48626.34"`, `bank_closing_balance: "41126.34"`, and one `missing_debit` discrepancy of `7500.00` with both bracketing transactions.
- **With more time**: Parse monthly PDF / NetBanking statements to fill gaps when SMS alerts are dropped by the carrier or phone OS.

---

### 3. Transfer Pairing Window (10 Minutes) and Greedy Nearest-First Matching
- **What the data showed**: Across `4821` and `9075`, 5 transfer pairs (10 transactions) move `₹31,000.00` each way (`₹62,000.00` total legs). The two legs rarely share the exact same minute because SMS delivery lags between banks.
- **What I chose**: Pair a `DEBIT` on account A and a `CREDIT` on account B as `TRANSFER` when both are non-card accounts, amounts match exactly, and `|debit_time - credit_time| <= 600` seconds. Sort candidate pairs by smallest gap first and match 1-to-1 without replacement.
- **With more time**: Use NEFT/IMPS/UTR reference numbers when both banks include them, so slow transfers taking longer than 10 minutes (like NEFT batches) still pair accurately without widening the time window.

---

### 4. Micro-Spend Rule (`<= ₹100.00` and `UPI` Prefix)
- **What the data showed**: `4821` has 52 micro transactions (`₹2,357.51`) and `9075` has 45 (`₹2,086.34`), totaling `₹4,443.85`.
- **What I chose**: Mark a transaction `MICRO` only when it is a `DEBIT`, on a non-card account, `amount <= 100.00`, and trimmed uppercase merchant starts with `UPI`. Everything else stays `SPEND` (unless paired as `TRANSFER`).
- **With more time**: Move merchant/category rules out of code into versioned config so small non-UPI recurring debits or card micro-spends can be handled cleanly.

---

### 5. Backfill Suspect Row Quarantine Policy & Data-Driven Detection
- **Decision**:
  1. **Quarantine structurally invalid rows** (unparseable `occurred_at`, invalid `direction`, or non-positive `amount <= 0`): exclude them from `DocumentStore` and report them in `BackfillReport.suspectRows()`.
  2. **Flag-and-migrate structurally valid anomalies** (do **not** silently quarantine them): write them to `DocumentStore` while reporting them in `BackfillReport.suspectRows()` for review.
  3. **Replace merchant keyword checks** (`WATER` / `TEA` / `CHAI`) with two data-driven checks run on deduplicated rows:
     - **Exact balance-leakage check**: `stated_balance != null && amount == stated_balance` (direct signature of `INC-2026-09-11`).
     - **Statistical outlier check**: `amount > 10 * p90` for the same `direction` when at least 5 deduplicated rows exist in that direction.
- **Why**:
  - Invalid rows cannot build a valid `NormalizedTxn` and must be quarantined instead of crashing the whole backfill.
  - Silently quarantining valid-schema outliers risks hiding real large payments (rent, tuition, annual utility bills) and breaks SQL <-> `DocumentStore` parity (`MISSING_DOCUMENT_TXN`) without a quarantine table.
  - Removing merchant keywords avoids false positives (like a legitimate `₹55,000.00` `WATER UTILITY BOARD` payment in a high-value dataset) while catching balance leakage on any merchant name. In `V2__seed.sql`, `m-legacy-0041` (`₹92,213.10`) exceeds `10 * p90` (`₹5,000.00`), while `corpus-a` has zero false positives (debit `max / p90 = 4.8x`, credit `max / p90 = 2.5x`).
- **With more time**: Add a dedicated quarantine table and review queue so confirmed `amount == stated_balance` rows can be held out intentionally and skipped by `ConsistencyChecker`.
