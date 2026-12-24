# Data Decisions

Things the sample data (`corpus-a` and `V2__seed.sql`) forced me to decide.

---

### 1. Credit card account (`3310`)
- **What showed up:** Account `3310` has 20 card spends totaling `₹23,941.15` and no micro transactions. Card SMS messages quote available credit limit, not bank balance.
- **What I did:** Kept it in `ledger.json` and `summary.json`, but excluded card accounts from transfers, micro-spend grouping, and balance checks. It used to be hardcoded as `"3310"`, which I replaced so card accounts come from the stored data (`is_card` / limit flag).
- **Later:** Track card billing cycles separately and link bill payments to the savings account debit.

### 2. Missing ₹7,500 on account `4821`
- **What showed up:** `corpus-a` produces 256 transactions instead of 257. Account `9075` matches every expected number to the paisa, while `4821` is short by exactly `₹7,500` in spend. On 29 July, the balance fell from `₹36,054.05` (after `IRCTC`) to `₹28,479.05` (after a `₹75` `UPI/STATIONERY` debit) — a drop of `₹7,575`.
- **What I did:** Left it as an honest gap in `reconciliation.json`: computed closing balance `48626.34`, bank closing balance `41126.34`, one `missing_debit` of `7500.00` with both surrounding messages.
- **Later:** Add monthly PDF / bank statement parsing so dropped SMS alerts can be filled from the statement.

### 3. Transfers within 10 minutes
- **What showed up:** Five pairs (10 transactions) move `₹31,000` each way between `4821` and `9075`. The two SMS alerts don't always land in the same minute.
- **What I did:** If a debit on one bank account and a credit on another have the exact same amount within 10 minutes, pair them as `TRANSFER` (closest time gap first, each row used once). Card accounts are excluded.
- **Later:** Match on bank reference / UTR numbers when both messages include them, so slower transfers (over 10 minutes) still match.

### 4. Micro-spend rule
- **What showed up:** `4821` has 52 small UPI debits (`₹2,357.51`) and `9075` has 45 (`₹2,086.34`).
- **What I did:** Count a row as `MICRO` only if it's a debit, not on a card, `₹100` or less, and the merchant starts with `UPI`.
- **Later:** Move these rules into config instead of code.

### 5. Suspect rows during backfill
- **What showed up:** Legacy seed data includes a `₹92,213.10` `UPI/WATER CAN` row from the old regex bug, plus no balance column on those old rows.
- **What I did:**
  - Broken rows (bad date, invalid direction, amount `<= 0`) are skipped and listed in the report so they can't crash the backfill or enter the document store.
  - Valid-looking weird rows (amount equals stated balance, or amount over 10× the 90th percentile for that direction with at least 5 rows) are flagged in the report but still migrated.
  - Replaced the old keyword check (`WATER` / `TEA` / `CHAI`) so big legitimate utility bills don't get flagged, while odd amounts on any merchant still show up (`₹92,213.10` vs V2 debit p90 of `₹5,000`). On `corpus-a`, nothing gets falsely flagged.
- **Later:** Add a proper quarantine table and review screen so confirmed bad rows can be held back cleanly without breaking consistency checks.
