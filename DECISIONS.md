# Decisions Log

Plain notes on what I chose, what I skipped, and why.

---

### 1. DynamoDB instead of MongoDB
- **Chose:** DynamoDB (running `dynamodb-local` in Docker / CI).
- **Skipped:** MongoDB.
- **Why:** This app only needs three reads: one month of transactions for an account, category totals for an account, and finding a transaction from a message id. DynamoDB forces you to design your keys around those exact reads instead of scanning everything later. It also lets you update the transaction, the category total, and the message pointers together in one atomic step. The catch was I don't have Docker on my laptop, so real DynamoDB checks ran in GitHub Actions CI.

### 2. One table instead of separate tables
- **Chose:** One table (`ledger`) holding all three item types with different `pk`/`sk` patterns (month in `pk` for transactions, `TOTAL#` for category totals, `MSG#` for pointers).
- **Skipped:** Separate tables for transactions, totals, and pointers.
- **Why:** Keeping them in one table means DynamoDB can update them together in a single transaction, and there is only one table to create and manage. Putting the month in the transaction key keeps the monthly list read small (about `828.2` items scanned out of `200,040` at 100k transactions). Putting UTC time at the start of the sort key makes newest-first ordering free.

### 3. What goes into the dedup key
- **Chose:** Account (last 4 digits), time rounded down to the minute in IST, direction, and amount (2 decimals) — hashed into one key. If two messages in the same minute have different stated balances, the balance is added so they stay separate.
- **Skipped:** Using `message_id` as the key, or fuzzy matching on merchant names.
- **Why:** `message_id` only identifies an upload, not the transaction — the same payment often comes in both SMS and email with different IDs. Merchant text changes across banks and channels (like `UPI/SWIGGY` vs `SWIGGY`), so including it would create duplicates. Rounding to the minute handles slight time differences between SMS and email, and adding the balance keeps two real identical payments in the same minute from merging.

### 4. Keeping message pointers separate (why Q3 reads 2 items)
- **Chose:** A small pointer item for each `message_id` that points to the real transaction's key.
- **Skipped:** Copying the full transaction under every `message_id`, or scanning the table for the id.
- **Why:** If you copy the full transaction under every message ID, changing a category later (for example to a transfer) means hunting down and updating every copy. A small pointer avoids that. The trade-off is Q3 takes two reads: one to read the pointer (`1`), and one to fetch the actual transaction (`1`), so `ScannedCount = 2` and `Count = 1`. That's still way better than scanning `200,040` items.

### 5. Storing category totals separately and updating them together
- **Chose:** One small total item per account and category, updated in the same atomic write whenever a transaction is added or its category changes.
- **Skipped:** Adding up transactions on every read, or updating the total in a separate step after saving.
- **Why:** Adding everything up on every read gets slower as history grows. Updating the total in a second step leaves wrong numbers if the app crashes in between. Doing it in one atomic write keeps the read tiny (always `4` items scanned and `4` returned) and avoids duplicate writes changing the totals.

### 6. Leaving the missing ₹7,500 gap alone
- **Chose:** Keep `corpus-a` at 256 transactions, show the real computed closing balance (`48626.34`) next to the bank closing balance (`41126.34`), and report the ₹7,500 difference clearly.
- **Skipped:** Creating a fake ₹7,500 transaction, resetting the running balance to match the bank, or letting `check-totals` pass with a hardcoded exception for account `4821`.
- **Why:** Between the `IRCTC` SMS (`₹36,054.05`) and the `UPI/STATIONERY` ₹75 debit (`₹28,479.05`) on 29 July, the balance dropped by ₹7,575, so ₹7,500 really is missing — probably a dropped SMS. There's no message proving what it was. Faking a row or hiding the gap makes reconciliation pointless. Earlier code reset the running balance and had a hardcoded pass for `4821`/`7500`; both were removed.

### 7. Suspect rows in backfill: flag vs quarantine
- **Chose:** Keep bad/unusable rows out (broken date, invalid direction, or amount `<= 0`). For rows that are valid but look weird (amount equals stated balance, or amount is over 10× the 90th percentile for that direction), flag them in the report but still copy them over.
- **Skipped:** Dropping every flagged row silently, and the old merchant-word check (`WATER` / `TEA` / `CHAI` over `₹50,000`).
- **Why:** Broken rows or zero/negative amounts can't become valid transactions, and a `₹0` row used to crash the whole backfill. On the other hand, silently dropping a huge valid-looking payment risks hiding real money (like rent or tuition) and makes SQL and DynamoDB disagree. Removing merchant words stopped false alarms on normal big bills while still catching the `₹92,213.10` legacy water-can row (above 10× `₹5,000`).

### 8. Failing loudly when DynamoDB isn't reachable
- **Chose:** `backfill` and `check-consistency` fail right away if `DYNAMO_ENDPOINT` is missing, wrong, or unreachable. `bench` also fails if an endpoint is given and can't be reached (or `--require-dynamo` is passed).
- **Skipped:** Falling back quietly to an in-memory store.
- **Why:** Before this fix, if DynamoDB wasn't up, `backfill` wrote to memory and threw the data away on exit while printing success. Even worse, `check-consistency` copied SQL into a fresh memory store and compared SQL to itself, so it always said everything matched. Failing clearly is much safer than pretending it worked.

### 9. Skipping failed and declined alerts
- **Chose:** Skip bank SMS/emails that say the payment failed, was declined, wasn't completed, or was rejected.
- **Skipped:** Skipping `REVERSAL` messages.
- **Why:** Failed or declined alerts often start with the same wording as real debits, so a new test corpus with them would inflate spend. I kept `REVERSAL` credits because `₹3,000` ATM withdrawal reversal in `corpus-a` actually adds money back to the account and the balance chain needs it.
