-- Migration V3: Add txn_key, stated_balance, balance_kind, is_card
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS txn_key VARCHAR(64);
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS stated_balance DECIMAL(14, 2);
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS balance_kind VARCHAR(10);
ALTER TABLE ledger ADD COLUMN IF NOT EXISTS is_card BOOLEAN DEFAULT FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS idx_ledger_txn_key ON ledger (txn_key);
