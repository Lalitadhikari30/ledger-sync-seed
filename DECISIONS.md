# Architecture Decision Records (ADRs)

> [!NOTE]
> TODO(Lalit): rewrite in your own words

---

### 1. Parser Architecture: Named Capture Regex per Bank Template vs AST / Grammar
- **Context**: Bank transaction alerts arrive via SMS and email across distinct bank formats (HDFC V1/V2/Card, ICICI V1/V2, email alerts).
- **Decision**: Implemented dedicated per-bank, per-template regex parsers with explicit named capture groups (`amt`, `dir`, `acct`, `when`, `merchant`), coordinated by a central allowlist registry (`Parsers.java`).
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — AST/formal grammar parsers introduce massive overhead and fragility for semi-structured natural language bank alerts.
  - TODO(Lalit): rewrite in your own words — Per-template regex bounds execution time and eliminates ReDoS risks.
  - TODO(Lalit): rewrite in your own words — Direct capture avoids global scanning traps that caused INC-2026-09-11 (where generic `.dd` search accidentally grabbed the stated balance instead of amount).
- **Outcomes & Metrics**:
  - 479 of 522 corpus-a messages parsed successfully.
  - 43 non-transactional messages correctly rejected (`{UNKNOWN_SENDER=22, BALANCE_ENQUIRY=7, OTP=8, FUTURE_MANDATE=2, PROMO=4}`).
  - Zero unhandled exceptions across 10,000 fuzzed inputs.

---

### 2. Storage Engine: DynamoDB Single-Table Design vs Relational / MongoDB
- **Context**: The mobile application requires high-performance, low-latency queries for monthly transaction lists, real-time category spending totals, and fast message-to-transaction resolution.
- **Decision**: Implemented a DynamoDB Single-Table Design (`ledger` table with string partition key `pk` and string sort key `sk`).
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — DynamoDB provides predictable single-digit millisecond latency regardless of table size.
  - TODO(Lalit): rewrite in your own words — Single-table design collocates transactions (`ACCT#{last4}#{yyyy-MM}`), category totals (`ACCT#{last4}`, `TOTAL#{CAT}`), and message pointers (`MSG#{id}`) in the same physical table.
  - TODO(Lalit): rewrite in your own words — Supports atomic transactions (`TransactWriteItems`) for safe duplicate ingestion and guarded category reclassifications.
- **Outcomes & Metrics**:
  - Q1 (Month transactions): 1:1 examined vs returned ratio (~813 items), 240x fewer reads than naive scan.
  - Q2 (Category totals): Exactly 4 items examined vs 4 returned (50,000x fewer reads than scanning).
  - Q3 (Message pointer): 1 query + 1 get (2 items examined, 1 returned).

---

### 3. Deduplication Strategy: Canonical Hash Key vs Fuzzy Matching
- **Context**: The mobile client uploads multiple evidence messages for the same underlying financial event (e.g. SMS and Email for the same card spend, or re-uploaded inbox messages).
- **Decision**: Strict deterministic canonical tuple hashing (`TxnKey = SHA-256(accountLast4 | occurredAtUtc | direction | amount)`), coupled with a "twin transaction" safety valve that permits identical simultaneous transactions if their source upload timestamps or merchants differ.
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — Fuzzy heuristic matching risks merging legitimate distinct rapid transactions (e.g. two separate ₹20 chai debits 5 minutes apart).
  - TODO(Lalit): rewrite in your own words — Canonical key calculation normalizes timestamps to UTC seconds and amounts to 2 decimal places, guaranteeing cross-device and cross-channel convergence regardless of message arrival order.
- **Outcomes & Metrics**:
  - Collapses 479 parsed messages in corpus-a into exactly 256 unique transactions.
  - Proven 100% order-independent across 20x random shuffle property tests.

---

### 4. Pipeline Decoupling: Zero-Dependency `src/main/java` via SPI vs Single Module
- **Context**: Ground Rule 0 mandates that `src/main/java` must compile with standard JDK 21 alone with no classpath or Gradle dependencies, while Phase 5 requires AWS DynamoDB SDK v2 integration.
- **Decision**: Decoupled the document store into an SPI interface (`DocumentStoreProvider` & `DocumentStore`) in `src/main/java`, with the AWS SDK implementation isolated in a separate Gradle sourceSet (`src/dynamo/java`). Loaded dynamically via `java.util.ServiceLoader`.
- **Rationale**:
  - TODO(Lalit): rewrite in your own words — Keeps the core ledger domain logic pure, lightweight, and independent of vendor SDKs.
  - TODO(Lalit): rewrite in your own words — Guarantees `./verify.sh` compiles directly with raw `javac` and zero network access.
  - TODO(Lalit): rewrite in your own words — Provides an in-memory document store fallback (`InMemoryDocumentStore`) when DynamoDB Local is unavailable.
- **Outcomes & Metrics**:
  - `./verify.sh` compiles in < 1 second with 0 external dependencies.
  - Production binary runs with AWS SDK when loaded via Gradle or container runtime.
