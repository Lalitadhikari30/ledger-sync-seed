# Future Work & Production Punch List (UNFINISHED.md)

This document outlines architectural and operational enhancements planned for future iterations of `ledger-sync`.

---

### 1. Change Data Capture (CDC) via DynamoDB Streams
- **Current State**: Transactions are written synchronously to DynamoDB and SQL via application service calls.
- **Next Step**: Enable DynamoDB Streams with AWS Lambda / Kafka Connect to stream transaction events asynchronously.
- **Value**: Enables real-time push notifications, fraud detection hooks, and live mobile dashboard updates without polling.

---

### 2. PDF & NetBanking Statement Ingestion
- **Current State**: Pipeline relies on opportunistic SMS and Email alert uploads. Lost messages (such as the missing ₹7,500.00 debit on account 4821) remain as honest gaps in the reconciliation report.
- **Next Step**: Add an automated monthly PDF / NetBanking e-statement parser with OCR capabilities.
- **Value**: Automatically reconciles missing SMS gaps against the authoritative monthly bank statement.

---

### 3. ML-Driven Merchant Classification Fallback
- **Current State**: Categorization relies on deterministic heuristics (UPI prefix for `MICRO`, 10-minute inter-account window for `TRANSFER`, and `CREDIT` for `INCOME`).
- **Next Step**: Train a lightweight embeddings-based classifier to disambiguate cryptic UPI VPAs (e.g. `paytm-1293847@paytm` -> Coffee Shop) into detailed categories like Food, Utilities, Travel, and Health.

---

### 4. Telemetry & Observability (OpenTelemetry & Prometheus)
- **Current State**: Audit logs and summary diff tables are printed to stdout and structured JSON files.
- **Next Step**: Integrate Micrometer / OpenTelemetry to emit real-time metrics:
  - `ledger_messages_parsed_total{bank, channel}`
  - `ledger_messages_skipped_total{reason}`
  - `ledger_consistency_drift_detected_total`
  - `ledger_query_duration_seconds{pattern="q1|q2|q3"}`
- **Value**: Real-time alerting in PagerDuty / Grafana when bank SMS template drift occurs in production.

---

### 5. Multi-Region Active-Active Deployment
- **Current State**: Single DynamoDB table instance.
- **Next Step**: Enable DynamoDB Global Tables with multi-region active-active write replication.
- **Value**: Sub-10ms read latencies for users across global regions with automated regional failover.
