# AI Collaboration Disclosure

> [!NOTE]
> TODO(Lalit): rewrite in your own words

---

### 1. Collaboration Overview & Tools Used
- **Tool**: Google Antigravity (Advanced Agentic Pair-Programming).
- **Workflow**: Autonomous phase-by-phase pair programming, interactive review checkpoints (after Phase 1, 3, 5, 8), real-time bash and test execution.
- **Author Role**: Lalit Adhikari (Architecture steering, constraint enforcement, verification of financial math, sanity checking).

---

### 2. Areas Where AI Excelled
- TODO(Lalit): rewrite in your own words — Boilerplate generation: scaffolded `DynamoDocumentStore`, SPI provider bindings, single-table indexing, and JUnit 5 test setups in minutes.
- TODO(Lalit): rewrite in your own words — Fuzz and property test generation: wrote `CorpusFuzzTest` simulating 10,000 random strings, Unicode injection, character drops, and malformed bank payloads.
- TODO(Lalit): rewrite in your own words — Mathematical parity checks: accurately implemented the cross-account balance-chain walking logic to isolate the lost debit on account 4821.

---

### 3. Areas Requiring Human Intervention & Domain Judgment
- TODO(Lalit): rewrite in your own words — The "One Honest Mismatch" (§3): AI initially pondered if an unparsed message or heuristic could find the 257th transaction. Human intervention reinforced the fundamental accounting rule: NEVER fabricate fake transactions to force a balance match.
- TODO(Lalit): rewrite in your own words — Strict zero-dependency JDK boundary: Human forced decoupling via SPI (`src/dynamo/java` separate sourceSet) to keep `verify.sh` compiling with raw JDK 21 `javac`.
- TODO(Lalit): rewrite in your own words — Refined transfer window logic: Human ensured card account 3310 was strictly excluded from transfer pairing and balance chains.

---

### 4. Concrete Example of AI Being Wrong & How It Was Corrected
- **Episode 1: Missing Pointer Repair Logic in DocumentStore (Phase 7)**:
  - *What AI proposed*: In `ConsistencyChecker.java`, to repair a detected `MISSING_POINTER`, AI proposed calling `docStore.writeTxn(txn)` assuming the store would re-insert the pointer.
  - *Why it was wrong*: In `InMemoryDocumentStore.java`, `writeTxn` checks `existingTxn = getItem(tpk, tsk)`. When the transaction already exists, it checks `if (existingMsgs.add(mid))`. Because the transaction item already contained the message ID in its `source_message_ids` list, `existingMsgs.add(mid)` returned `false`. As a result, `newMsgs` was empty and the deleted pointer item was silently skipped, causing `ConsistencyCheckerTest` to fail.
  - *How it was corrected*: Human directed the addition of an explicit `docStore.writePointer(messageId, txn)` primitive in `DocumentStore`, which directly writes the pointer item (`pk = MSG#{id}`, `sk = TXN`) regardless of the transaction item's existing set.

- **Episode 2: H2 Database Migration Compatibility (Phase 3)**:
  - *What AI proposed*: AI attempted to connect to H2 using standard connection modes which threw syntax errors on `id IDENTITY PRIMARY KEY` in frozen `V1__initial.sql`.
  - *How it was corrected*: Corrected the JDBC URL to use `;MODE=LEGACY`, enabling H2 2.2+ to execute the legacy syntax without modifying the frozen V1 migration file.
