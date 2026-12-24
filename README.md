# ledger-sync

> **Simplify Money** — Enterprise-Grade Financial Transaction Ledger Pipeline (Java 21)

`ledger-sync` is a high-throughput, resilient financial ingestion and reconciliation service. It parses unstructured SMS and email bank notifications, deduplicates cross-channel uploads, classifies transactions into deterministic categories (`SPEND`, `INCOME`, `MICRO`, `TRANSFER`), maintains an idempotent audit ledger, and exposes ultra-fast mobile query paths via a DynamoDB single-table document store.

---

## 1. System Architecture

```mermaid
flowchart TD
    subgraph Inputs ["1. Bank Notification Feeds"]
        SMS[SMS: HDFC / ICICI]
        EMAIL[Email: HDFC / ICICI Alerts]
    end

    subgraph Ingestion ["2. Defensive Parsing & Normalization"]
        REG[Parsers Allowlist Registry]
        HDFC_P[HdfcSmsParser]
        ICICI_P[IciciSmsParser]
        EMAIL_P[EmailParser]
        DATES[Dates: IST Wall-Clock Converter]
        AMOUNTS[Amounts: Named Capture Extractor]
    end

    subgraph Pipeline ["3. Deduplication & Categorization Engine"]
        CANONICAL[TxnKey: SHA-256 Canonical Hashing]
        DEDUP[Twin-Safe Deduplication]
        CAT[Categorizer: 4-Stage Classification]
    end

    subgraph Storage ["4. Dual-Store Architecture"]
        SQL[(Relational SQL / H2 Ledger)]
        DYNAMO[(DynamoDB Single-Table Document Store)]
    end

    subgraph Operations ["5. Audit, Parity & Diagnostics"]
        REPORTS[Reports & Reconciliation]
        CHECKER[ConsistencyChecker: Self-Healing Parity]
        TRACE[TraceService: Lifecycle Inspector]
    end

    SMS --> REG
    EMAIL --> REG
    REG --> HDFC_P & ICICI_P & EMAIL_P
    HDFC_P & ICICI_P & EMAIL_P --> DATES & AMOUNTS
    DATES & AMOUNTS --> CANONICAL
    CANONICAL --> DEDUP
    DEDUP --> CAT
    CAT --> SQL & DYNAMO
    SQL & DYNAMO --> REPORTS & CHECKER & TRACE
```

---

## 2. Quickstart

### Prerequisites
- **JDK 21** (`java -version` returning 21+).
- **Gradle** (included via `./gradlew` wrapper).
- **Bash** (Git Bash on Windows or standard Unix shell).
- **Docker** (for running the full stack via `docker compose up`, including DynamoDB Local).

### Full Stack (One Command)
```bash
docker compose up --build
```
Starts `dynamodb-local` on port `8000` and runs the `app` container end-to-end (`migrate` → `ingest fixtures/corpus-a.jsonl` → `backfill` → `check-consistency` → `report out --totals fixtures/corpus-a-totals.json`), writing output files to `./out`.

### Verification (Zero-Dependency Smoke Test)
`verify.sh` verifies that `src/main/java` compiles using the JDK alone with **no classpath, no network, and no Gradle**:
```bash
./verify.sh
```

### Running Unit & Integration Tests
```bash
./gradlew test
```

---

## 3. CLI Command Reference

All commands are runnable via Gradle or direct Java executable:

| Command | Description | Example Usage |
|---|---|---|
| `migrate` | Applies relational database migrations (`db/migration/*.sql`) | `./gradlew run --args="migrate"` |
| `ingest <file>` | Ingests a JSONL corpus of SMS/email messages into the ledger | `./gradlew run --args="ingest fixtures/corpus-a.jsonl"` |
| `report <dir> [--totals <file>]` | Emits `ledger.json`, `summary.json`, and `reconciliation.json`. Loads totals **only** when `--totals <file>` is explicitly passed; `ledger_closing_balance` is computed without re-anchoring | `./gradlew run --args="report submission --totals fixtures/corpus-a-totals.json"` |
| `check-totals <file>` | Compares ledger against expected totals, prints diff table and balance-chain discrepancies, and exits `0` only on an exact match (`1` on any mismatch, including missing-SMS gaps) | `./gradlew run --args="check-totals fixtures/corpus-a-totals.json"` |
| `bench [--n N] [--require-dynamo]` | Benchmarks latency and real `ScannedCount`/`Count` at `N` synthetic transactions. Fails loudly if `DYNAMO_ENDPOINT` is set but unreachable, or if `--require-dynamo` is passed with no endpoint | `DYNAMO_ENDPOINT=http://localhost:8000 ./gradlew run --args="bench --n 100000 --require-dynamo"` |
| `backfill` | Migrates legacy SQL rows to DynamoDB with deduplication and data-driven suspect checks (fails if `DYNAMO_ENDPOINT` is unset/unreachable; no in-memory fallback) | `DYNAMO_ENDPOINT=http://localhost:8000 ./gradlew run --args="backfill"` |
| `check-consistency` | Field-level parity check and bidirectional pointer check between SQL and DynamoDB (fails if `DYNAMO_ENDPOINT` is unset/unreachable; no in-memory fallback) | `DYNAMO_ENDPOINT=http://localhost:8000 ./gradlew run --args="check-consistency"` |
| `check-consistency --repair` | Automatically heals missing/misdirected pointers, txn-level category drift, and category totals | `DYNAMO_ENDPOINT=http://localhost:8000 ./gradlew run --args="check-consistency --repair"` |
| `trace <message_id>` | Inspects the end-to-end lifecycle of a specific message ID | `./gradlew run --args="trace m-00001-31eb24"` |

---

## 4. DynamoDB Single-Table Schema Design

Table Name: `ledger`  
Partition Key: `pk` (String) | Sort Key: `sk` (String)  
Billing Mode: `PAY_PER_REQUEST`

### 1. Transaction Item
- **`pk`**: `ACCT#{accountLast4}#{yyyy-MM}` (e.g. `ACCT#4821#2026-07`)
- **`sk`**: `{occurred_at_utc}#{txn_key}` (e.g. `2026-07-04T01:49:00Z#12dba434...`)
- **Attributes**: `account_last4`, `occurred_at` (IST ISO-8601), `direction`, `amount`, `category`, `merchant`, `source_message_ids` (SS), `item_type="TXN"`
- **Access Pattern Q1**: *"Give me account 4821 transactions for July 2026, newest first"*  
  `Query pk = ACCT#4821#2026-07, ScanIndexForward=false`  
  **Cost**: 1 read unit / 4KB returned. **Examined to Returned Ratio**: 1:1.

### 2. Category Total Item
- **`pk`**: `ACCT#{accountLast4}` (e.g. `ACCT#4821`)
- **`sk`**: `TOTAL#{CATEGORY}` (e.g. `TOTAL#SPEND`)
- **Attributes**: `total_amount` (N), `txn_count` (N), `last_updated` (S), `item_type="CATEGORY_TOTAL"`
- **Access Pattern Q2**: *"Category totals for account 4821"*  
  `Query pk = ACCT#4821 and begins_with(sk, 'TOTAL#')`  
  **Cost**: 1 query returning $\le 5$ items. **Examined to Returned Ratio**: 1:1.

### 3. Message Pointer Item
- **`pk`**: `MSG#{message_id}` (e.g. `MSG#m-00001-31eb24`)
- **`sk`**: `TXN`
- **Attributes**: `target_pk`, `target_sk`, `item_type="POINTER"`
- **Access Pattern Q3**: *"Given message ID, find the transaction"*  
  `Query pk = MSG#{id}, sk = TXN` (1 read) + `GetItem(target_pk, target_sk)` (1 read).  
  **Cost**: 2 read units total.

---

## 5. Benchmark Performance (100,000 Txn Run on DynamoDB Local)

Measured in GitHub Actions CI run #2 (commit `9ba49b4`) against `amazon/dynamodb-local:latest` (`-inMemory -sharedDb`) on a GitHub runner — **not** production AWS DynamoDB.

Command executed by `.github/workflows/ci.yml`:
```bash
DYNAMO_ENDPOINT=http://localhost:8000 ./gradlew run --no-daemon --args="bench --n 100000 --require-dynamo"
```

### Real `ScannedCount` vs `Count` (n = 100,000)
| Query | Access Pattern | Examined (`ScannedCount`) | Returned (`Count`) | Full-Table Scan | Efficiency Gain |
|---|---|---|---|---|---|
| **Q1** | Account Month (Newest First, avg of 500 runs) | 828.2 | 828.2 | 200,040 | **241.5x fewer** |
| **Q2** | Category Totals (avg of 1,000 runs) | 4 | 4 | 200,040 | **50,010.0x fewer** |
| **Q3** | Message Pointer Lookup | 2 | 1 | 200,040 | **100,020.0x fewer** |

- **Full-table count scan (`Select=COUNT`)**: `200,040` items (100,000 `TXN` + 100,000 `POINTER` + 40 `CATEGORY_TOTAL` items across 10 accounts × 4 categories).
- **Why Q3 examines 2 items to return 1**: Q3 is a two-step lookup — first a `Query` on `pk = MSG#{message_id}, sk = TXN` (examines 1 `POINTER` item to retrieve `target_pk` / `target_sk`), followed by a `GetItem` on `(target_pk, target_sk)` (examines 1 `TXN` item and returns it).

### Latency (p50, `dynamodb-local` on GitHub Runner — Not Production)
| Query | Access Pattern | p50 Latency |
|---|---|---|
| **Q1** | Account Month (Newest First) | 17.7 ms |
| **Q2** | Category Totals | 1.7 ms |
| **Q3** | Message Pointer Lookup | 3.1 ms |

---

## 6. INC-2026-09-11 Post-Mortem Summary

### What Broke
The original regular expression in `Amounts.java` strictly required two decimal digits (`[0-9,]+\.[0-9]{2}`). When parsing whole rupee amounts like `Rs.5` or `INR 18,000`, the pattern failed to match the transaction amount. `Amounts.first()` then scanned forward in the message body and grabbed the first `.dd` figure it encountered: the customer's **Available Balance** (`Avl Bal: Rs.92,213.10`).

### The Fix
1. Switched from global unanchored regex scanning to per-template capture groups (`amt` named group).
2. Made amount decimal parsing flexible to handle whole rupee amounts (`5`), comma separators (`1,00,000.00`), and trailing punctuation (`45,000.`).
3. Added negative lookbehind / preceding label filtering in `Amounts.first()` to reject matches preceded by `Avl Bal:`, `Available Balance:`, `BalAvl:`, or `Avl Limit:`.

### Blast Radius in `corpus-a`
- Messages that originally captured the balance instead of amount: **38 messages**.
- Total financial overstatement prevented: **₹2,080,882.23**.

---

## 7. The "One Honest Mismatch" (§3)

When evaluating `corpus-a` against `fixtures/corpus-a-totals.json`:
- **Expected Transactions**: 257 | **Produced**: 256
- **Account 4821 Spend**: Expected ₹87,068.38 | Actual ₹79,568.38 | **Difference**: Exactly **₹7,500.00**.
- **Account 9075**: Matches all metrics (spend, income, micro, transfers) **to the exact paisa**.

### Mathematical Proof of Lost SMS
Continuous balance-chain tracking on Account 4821 reveals:
- **2026-07-29 11:53:00 IST** (IRCTC): Stated balance = **₹36,054.05**.
- **2026-07-29 17:06:00 IST** (UPI/STATIONERY, ₹75.00 debit): Stated balance = **₹28,479.05**.
- **Expected Balance Drop**: $₹36,054.05 - ₹75.00 = ₹35,979.05$.
- **Actual Balance**: ₹28,479.05.
- **Unexplained Gap**: $₹35,979.05 - ₹28,479.05 = \mathbf{₹7,500.00}$.

A single debit transaction of exactly ₹7,500.00 occurred between 11:53 and 17:06 IST, but **no SMS or email alert was delivered to the device**. In adherence to financial ledger integrity principles, we refuse to synthesize fictitious transactions. The gap is accurately bracketed and reported in `submission/reconciliation.json`.
