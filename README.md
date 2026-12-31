# Evora - Distributed Job Queue & Workload Engine

[![Java](https://img.shields.io/badge/Java-17%2B-c85a32.svg?style=flat-square)]()
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-FOR%20UPDATE%20SKIP%20LOCKED-141214.svg?style=flat-square)]()
[![Audit Log](https://img.shields.io/badge/Audit%20Log-job__events-4ea674.svg?style=flat-square)]()
[![License](https://img.shields.io/badge/License-MIT-332d2c.svg?style=flat-square)]()

**Evora** is a distributed job queue built on PostgreSQL row-level locking primitives (`FOR UPDATE SKIP LOCKED`) with HikariCP connection pooling, a transactional `job_events` audit log, and a lightweight Java HTTP client/worker SDK (`com.evora.client`).

---

## Key Engineering Features

* **Lock-Free Concurrent Polling (`FOR UPDATE SKIP LOCKED`)**: Atomic tuple reservation via `UPDATE ... WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING *` with configurable visibility leases (`locked_until`) and monotonic `lease_version` fencing.
* **Transactional Audit Log (`job_events`)**: Job inserts, completions, retries, cancellations, and DLQ transitions append immutable audit events to `job_events` in the same PostgreSQL transaction as `jobs`.
* **Idempotent Job Submission**: `INSERT INTO jobs ... ON CONFLICT (idempotency_key) DO NOTHING RETURNING *` prevents duplicate job creation under concurrent retries.
* **Lease-Based Visibility Timeout Sweeper**: `VisibilityTimeoutSweeper` runs every 10 seconds to atomically requeue expired `RUNNING` jobs or escalate them to `DLQ` once `attempt_count >= max_attempts`.
* **Java Client & Worker SDK (`com.evora.client`)**: `EvoraClient` and `EvoraWorker` provide polling (by specific `queue` or priority fallback `critical -> high -> default -> bulk`), 15-second background lease heartbeats, and automatic handler interruption on `JOB_EVICTED`.
* **API Security & Rate Limiting**: `X-API-Key` / `Bearer` authentication enabled by default (`EVORA_API_KEY`, or an ephemeral generated key at startup), separate admin key enforcement (`EVORA_ADMIN_KEY`) for `/admin/reset` and `/jobs/dlq/purge`, bounded token-bucket rate limiting, and UTF-8 payload size bounds (512 KB).

---

## System Architecture

```mermaid
graph TD
    SDK[EvoraClient & EvoraWorker] --> API[HttpServer - NioFlow]
    HTTP[Polyglot HTTP Producers/Workers] --> API

    API --> Handler[SubmitJobCommandHandler]
    API --> Dispatcher[PriorityWorkerDispatcher]
    API --> Lifecycle[JobLifecycleManager]

    Handler -->|TX: jobs + job_events| PG[(PostgreSQL: jobs & job_events)]
    Dispatcher -->|FOR UPDATE SKIP LOCKED| PG
    Lifecycle -->|TX: jobs + job_events| PG
    Sweeper[VisibilityTimeoutSweeper] -->|Atomic Sweep| PG
    API -->|Queue Stats| PG
```

---

## Quickstart

### 1. Launch Infrastructure (PostgreSQL)
```bash
docker-compose up -d
```

### 2. Configure Environment
Copy `.env.example` to `.env` and set `EVORA_API_KEY` (if unset, an ephemeral key is generated and logged at startup):
```bash
cp .env.example .env
```

### 3. Start Evora Engine Server
```bash
mvn clean compile exec:java -Dexec.mainClass="com.evora.EvoraApplication"
```

### 4. Run Runnable SDK Demo
```bash
EVORA_API_KEY=your-api-key mvn exec:java -Dexec.mainClass="com.evora.demo.EvoraWorkerDemo"
```

### 5. Run Test Suite
```bash
mvn clean test
```

## License

Evora is open-source software licensed under the [MIT License](LICENSE).
