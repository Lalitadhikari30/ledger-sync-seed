# AI Disclosure

### Tools used
- **Google Antigravity** for writing most of the code, tests, CI workflow updates, follow-up fixes (`3a986bf..9ba49b4`), and documentation drafts.
- **My role was** checking the local repo against GitHub, giving the ordered list of fixes and constraints (failing test first, one commit per fix, don't touch frozen files), running and enabling GitHub Actions CI on my fork, catching the CI failure in `DynamoDocumentStoreIT` line 68, pointing out the trailing-zeros cause, checking both CI benchmark runs matched (`828.2`, `4`, `2/1`), and reviewing the final docs.

---

### Where the AI output went wrong

#### 1. DynamoDB trailing zeros bug (`9ba49b4`)
The AI read money back from DynamoDB as a plain `BigDecimal` without forcing 2 decimal places. DynamoDB strips trailing zeros from numbers — so `100.00` came back as `100` and `2499.50` came back as `2499.5`. Because `NormalizedTxn` rejects anything without scale 2, CI run #1 failed on `DynamoDocumentStoreIT` line 68 with `IllegalArgumentException`.

Local tests missed it because the in-memory store keeps Java `BigDecimal` objects as-is, and `DynamoDocumentStoreIT` was skipped on my laptop without Docker. The fix added a stubbed test returning `"100"` and `"2499.5"`, restored scale 2 when reading numbers back from DynamoDB (without editing `NormalizedTxn`), and turned on full exception output in Gradle test logs. CI run #2 passed.

#### 2. Missing pointer repair
For fixing a deleted message pointer, the first draft called the normal transaction write helper, assuming it would recreate the pointer. Because the transaction already existed and already listed that message id, the merge branch skipped recreating the pointer. It was replaced with a direct pointer write method.

#### 3. H2 compatibility on `V1__initial.sql`
The first JDBC URL failed on `IDENTITY PRIMARY KEY` in the frozen V1 migration under H2 2.2. Adding `MODE=LEGACY` to the URL fixed it without touching the frozen file.

#### 4. Early shortcuts that had to be removed
Earlier drafts took shortcuts that didn't hold up on review: falling back to memory when DynamoDB wasn't reachable, silently loading `corpus-a-totals.json` when `--totals` wasn't passed, hardcoding `3310`/`4821`/`9075`/`7500`, printing estimated benchmark counts instead of real `ScannedCount`/`Count`, checking merchant keywords (`WATER`/`TEA`/`CHAI`) in backfill, and resetting `ledger_closing_balance` after a gap. All of those were replaced with test-first fixes.
