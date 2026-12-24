# What's Unfinished / Unverified

Only items that are actually unfinished or have not yet been verified:

- **`docker compose up --build` live smoke test**: Not executed locally because Docker is not installed on this machine, and CI starts `dynamodb-local` directly rather than running Compose. `installDist` was built and checked locally (`ledger-sync-0.1.0.jar`, `ledger-sync-dynamo-0.1.0.jar`, `dynamodb-2.25.16.jar`, `h2-2.2.224.jar`).
- **Dedicated quarantine table / review workflow for backfill outliers**: Structurally invalid rows (`occurred_at`, `direction`, `amount <= 0`) are quarantined, while valid-schema suspect rows (`amount == stated_balance` or `> 10x p90`) are flagged in `BackfillReport.suspectRows()` and still migrated to preserve SQL <-> `DocumentStore` parity (see `DATA_DECISIONS.md` §5).
- **`./gradlew selfCheck` Gradle task JDK selection**: Uses the JDK on `PATH` (failed locally when JDK 17 was on `PATH` while classes were compiled for Java 21). Running `SelfCheck` directly with JDK 21 and running `./verify.sh` with JDK 21 both work.
- **Single missing SMS in `corpus-a`**: Account `4821` is short by `₹7,500.00` (256 txns vs 257 expected; computed closing balance `48626.34` vs bank closing `41126.34`) between `2026-07-29T11:53:00+05:30` and `17:06:00+05:30`. Reported honestly as a discrepancy; recovering it requires an authoritative bank statement / PDF parser.
- **Author-owned write-ups**: `DECISIONS.md` (currently 4 entries vs 8–10 requested, with `TODO(Lalit)` markers) and `AI_DISCLOSURE.md` (with `TODO(Lalit)` markers) still need to be rewritten in the author's own words. `DATA_DECISIONS.md` §1–4 also retain `TODO(Lalit)` markers.
- **Non-code assignment deliverables**: Task 0 (app profile, 3 referrals, feedback one-pager), Task 1 (Track teardown with screenshots), walkthrough recording (max 5 min), and updated CV are outside this repository.

*(Completed in CI run #2 on commit `9ba49b4`: `DynamoDocumentStoreIT` and `bench --n 100000 --require-dynamo` passed against `amazon/dynamodb-local:latest`; real `ScannedCount`/`Count` numbers are recorded in `README.md` §5.)*
