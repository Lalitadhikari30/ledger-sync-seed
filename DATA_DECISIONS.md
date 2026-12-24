# Data Decisions & Domain Modeling

> [!NOTE]
> TODO(Lalit): rewrite in your own words

---

### 1. Exclusion of Credit Card (Account 3310) from Savings Totals Comparison
- **Fact & Number**: Account 3310 has 20 transactions totaling ₹23,941.15 in spend, with 0 micro transactions.
- **Decision**: Account 3310 is reported in `ledger.json` and `summary.json`, but is excluded from `fixtures/corpus-a-totals.json` parity comparison.
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — `fixtures/corpus-a-totals.json` only tracks depository bank savings accounts (4821 and 9075), which have opening/closing balance chains.
  - TODO(Lalit): rewrite in your own words — Credit cards do not represent depository cash balances; SMS alerts state "Avl Limit" (available credit line), not a chainable opening/closing account balance.

---

### 2. The Honest Mismatch: Account 4821 ₹7,500.00 Discrepancy
- **Fact & Number**: Account 4821 recorded spend is ₹79,568.38 vs expected ₹87,068.38 — short by exactly ₹7,500.00 (and 256 unique transactions vs 257 expected).
- **Decision**: Refuse to fabricate a synthetic transaction; report the exact ₹7,500.00 discrepancy in `reconciliation.json` with temporal bracketing.
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — Mathematical balance-chain reconciliation proves that between 2026-07-29 11:53:00 IST (IRCTC debit, stated balance ₹36,054.05) and 2026-07-29 17:06:00 IST (UPI/STATIONERY debit, stated balance ₹28,479.05), the bank balance dropped by ₹7,575.00, but only a single ₹75.00 transaction was evidenced by an SMS.
  - TODO(Lalit): rewrite in your own words — Exactly ₹7,500.00 disappeared due to a missing debit alert (lost SMS in the wild).
  - TODO(Lalit): rewrite in your own words — Synthesizing fake transactions corrupts audit integrity; an honest ledger detects and reports missing evidence to the user rather than faking data.

---

### 3. Transfer Pairing Window (10 Minutes) and Deterministic Tie-Breaking
- **Fact & Number**: In corpus-a, exactly 5 transfer pairs (10 transactions) exist between accounts 4821 and 9075 totaling ₹31,000.00 each way (total ₹62,000.00 in transfers).
- **Decision**: A DEBIT on account A and CREDIT on account B are classified as a `TRANSFER` if:
  1. Both are non-card accounts.
  2. Amounts match exactly to the paisa.
  3. Absolute time gap $|t_{debit} - t_{credit}| \le 600\text{ seconds}$ (10 minutes).
  4. Candidate pairs are sorted by smallest time gap first, matching nearest timestamps greedily without replacement.
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — IMPS/NEFT/UPI inter-bank transfers typically clear within seconds, but network transmission and SMS delivery delays routinely introduce a 1-5 minute window.
  - TODO(Lalit): rewrite in your own words — A 10-minute threshold safely captures legitimate inter-account transfers while preventing accidental pairing of recurring unrelated transactions on different days.
  - TODO(Lalit): rewrite in your own words — Nearest-first tie breaking ensures deterministic pairing even when multiple identical-amount transfers occur close together.

---

### 4. Micro-Spend Threshold (₹100.00) and UPI Prefix Rule
- **Fact & Number**: Corpus-a contains 52 micro transactions on account 4821 (₹2,357.51) and 45 micro transactions on account 9075 (₹2,086.34). Total MICRO spend across both accounts is ₹4,443.85 (97 transactions).
- **Decision**: A transaction is categorized as `MICRO` if and only if:
  1. It is a `DEBIT`.
  2. Account is a non-card account.
  3. Amount is $\le ₹100.00$.
  4. Merchant name starts with `UPI` (case-insensitive, e.g. `UPI/CHAIWALA`, `UPI/MILK BOOTH`).
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — Follows the product specification for rolled-up micro-spending.
  - TODO(Lalit): rewrite in your own words — Excludes card transactions (e.g. ₹5.00 card authorization) and non-UPI debits (e.g. bank charges or SMS fees), keeping micro spend strictly aligned with daily UPI pocket expense habits.

---

### 5. Backfill Suspect Row Quarantine Policy & Data-Driven Detection
- **Decision**:
  1. **Quarantine structurally invalid rows** (unparseable `occurred_at`, invalid `direction`, or non-positive `amount <= 0`): exclude them from `DocumentStore` and report them in `BackfillReport.suspectRows()`.
  2. **Flag-and-migrate structurally valid anomalies** (do **not** silently quarantine them): write them to `DocumentStore` while reporting them in `BackfillReport.suspectRows()` for operator review.
  3. **Replace merchant keyword checks** (`WATER` / `TEA` / `CHAI`) with two purely data-driven checks run on deduplicated rows:
     - **Exact balance-leakage check**: `stated_balance != null && amount == stated_balance` (direct signature of `INC-2026-09-11`).
     - **Statistical outlier check**: `amount > 10 * p90` for the same `direction` when at least 5 deduplicated rows exist in that direction.
- **Rationale**:
  - Structurally invalid rows cannot construct a valid `NormalizedTxn` and must be quarantined instead of crashing the entire backfill.
  - Silently quarantining valid-schema outliers risks hiding legitimate large payments (e.g., rent, tuition, annual utility bills) and breaks SQL <-> `DocumentStore` parity checks (`MISSING_DOCUMENT_TXN`) without a dedicated quarantine table/workflow.
  - Removing merchant keywords eliminates false positives (e.g., a legitimate `₹55,000.00` `WATER UTILITY BOARD` payment in a high-value dataset) while catching balance leakage on any merchant name (e.g., `m-legacy-0041` `₹92,213.10` exceeds `10 * p90` of `₹5,000.00` in `V2__seed.sql`, with zero false positives in `corpus-a` where debit `max / p90 = 4.8x` and credit `max / p90 = 2.5x`).
- **Follow-up**: When a dedicated quarantine table and human review queue are added, rows matching `amount == stated_balance` can be routed there with an explicit audit marker so `ConsistencyChecker` excludes them intentionally.
