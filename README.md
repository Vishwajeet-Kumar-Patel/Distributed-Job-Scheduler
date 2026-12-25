# Distributed Job Scheduler & Task Orchestration Platform

A production-grade, fault-tolerant distributed job scheduling platform built on Java 21, Spring Boot 3, PostgreSQL, and Redis. It operates similarly to a simplified Quartz Scheduler, Airflow, or AWS EventBridge.

---

## 🚀 Key Features

* **Distributed Lock Management**: Uses Redis `SETNX` locking to ensure only one worker processes a job instance overall, guarding against duplicate execution.
* **Database-native Poller**: Employs `SELECT FOR UPDATE SKIP LOCKED` in PostgreSQL, preventing race conditions when multiple scheduler instances poll due jobs concurrently.
* **Priority Queues**: Features three distinct Redis priority queues (`jobs:high`, `jobs:medium`, `jobs:low`) pulled by workers using non-blocking, priority-ordered blocking pops (`BRPOP`).
* **JWT & RBAC Security**: Secured with stateless JWT authentication. Role-Based Access Control distinguishes `ROLE_ADMIN` (view all, trigger retries, delete) and `ROLE_USER` (manage own jobs).
* **Robust Failures & Retries**: Implements exponential backoff (Attempt 1 → 5s, Attempt 2 → 30s, Attempt 3 → 120s). Recurring tasks failed instances are scheduled as isolated one-time retries so the main cron schedule remains on track.
* **Orphan Job Recovery**: Monitors worker node heartbeats. If a worker fails to send a heartbeat within 30 seconds, it is marked inactive, and any running jobs on that node are automatically recovered and rescheduled.
* **Timeout Guards**: Enforces execution timeouts dynamically, aborting jobs exceeding limits and triggering retries.
* **Telemetry & Prometheus Metrics**: Exposes metrics (totals, success/failure counters, execution times, queue sizes, active workers) via Micrometer, integrated with `/actuator/prometheus`.
* **Web Dashboard**: Provides sign-in/registration, job scheduling and history, live status and queue metrics, worker monitoring, and failed execution review.

---

## 🛠️ Tech Stack

* **Language**: Java 21
* **Framework**: Spring Boot 3.3.0, Spring Security (JWT), Spring Data JPA
* **Database**: PostgreSQL (relational state store & lock mechanism)
* **Cache/Broker**: Redis (blocking lists, locking, heartbeat checks)
* **Testing**: JUnit 5, Mockito, Testcontainers (PostgreSQL & Redis integration)
* **Infrastructure**: Docker, Docker Compose

---

## 📐 Architecture Design

```mermaid
graph TD
    Client[Client / Dashboard] -->|REST APIs| REST[Spring Boot App / REST Controller]
    REST -->|JPA| DB[(PostgreSQL)]
    
    Scheduler[Scheduler Service] -->|SELECT FOR UPDATE SKIP LOCKED| DB
    Scheduler -->|Push Job ID| RedisQueue{Redis Priority Queues}
    
    RedisQueue -->|Pull/Execute| Workers[Worker Thread Pool]
    Workers -->|SETNX Lock| RedisLock[Redis Distributed Lock]
    Workers -->|Update Status| DB
    
    Heartbeat[Heartbeat Monitor] -->|Register / Keepalive| RedisWorkerRegistry[Worker Nodes Table]
```

### Flow of Execution
1. **Creation**: User registers/logs in and creates a job (`POST /jobs`).
2. **Polling**: The `JobPollingScheduler` queries the database for due jobs (`scheduled_at <= NOW()` and `status = PENDING` / `RETRYING`) using a query with `SKIP LOCKED`.
3. **Dispatch**: For one-time jobs, status is updated to `QUEUED`. For recurring jobs, the scheduler calculates the next run time using `CronExpression`, updates the job's next schedule time, and schedules an execution run. The execution ID is pushed to the Redis priority queue.
4. **Execution**: A worker thread popping from Redis pulls the item, locks `lock:job:{jobId}` in Redis, updates status to `RUNNING` in PostgreSQL, and processes the job within a timeout.
5. **Completion**: Upon success, status updates to `SUCCESS`. Upon failure, retry is scheduled (exponential backoff) or fails permanently. Finally, the lock is released.

---

## 📦 Database Schema

We define optimized indexes for fast polling and history lookups:
* `idx_jobs_status_scheduled` on `jobs(status, scheduled_at)`
* `idx_job_executions_status_scheduled` on `job_executions(status, scheduled_at)`
* `idx_worker_nodes_heartbeat` on `worker_nodes(last_heartbeat)`

---

## 🔌 API Documentation

### Authentication Endpoints
* **`POST /auth/register`**: Register a regular user.
  ```json
  {
    "username": "scheduler-user",
    "password": "password123"
  }
  ```
  Public registration always creates a regular user. To grant administrator access, update the account's role directly in PostgreSQL from a trusted admin session:
  ```sql
  UPDATE users SET role = 'ROLE_ADMIN' WHERE username = 'your-user';
  ```
* **`POST /auth/login`**: Authenticate and retrieve JWT token.
  ```json
  {
    "username": "admin",
    "password": "password123"
  }
  ```

### Job Management Endpoints (Requires `Authorization: Bearer <token>`)
* **`POST /jobs`**: Schedule a new job.
  * *One-time Job Example*:
    ```json
    {
      "name": "Daily Report",
      "type": "ONETIME",
      "scheduleTime": "2026-07-10T10:00:00",
      "priority": "HIGH",
      "retryCount": 3,
      "timeout": 60
    }
    ```
    `scheduleTime` is a UTC timestamp without an offset. The dashboard converts the selected browser-local time to UTC before sending it.
  * *Recurring Job Example*:
    ```json
    {
      "name": "Clean Audit Logs",
      "type": "RECURRING",
      "cronExpression": "0 0 12 * * ?",
      "priority": "MEDIUM",
      "retryCount": 2,
      "timeout": 30
    }
    ```
    Cron expressions are evaluated in UTC.
* **`GET /jobs`**: Get list of jobs (Users see their own; Admins see all).
* **`GET /jobs/{id}`**: Get job details along with execution history.
* **`DELETE /jobs/{id}`**: Delete a job configuration.
* **`GET /jobs/status`**: Return count of jobs grouped by status.
* **`POST /jobs/retry/{jobId}`** (*Admin Only*): Manually retry a failed job immediately.

### Observability & Worker Registry Endpoints
* **`GET /jobs/metrics`**: JSON payload summarizing job stats, queue sizes, and worker counts.
* **`GET /jobs/workers`**: List of all registered worker nodes and their heartbeat timestamps.
* **`GET /jobs/failed-jobs`**: Exposes all failed job executions.
* **`GET /actuator/prometheus`**: Exposes Prometheus-scraped metrics.

---

## ⚙️ How to Run Locally

### Requirements

* Java 21 or newer
* Maven 3.9+
* Docker Desktop (or another Docker Engine) for PostgreSQL and Redis

### Start the complete app with Docker

The browser dashboard is served by Spring Boot at the same origin as its REST API; no separate frontend build or Node.js install is required. In PowerShell, from the repository root:

1. Make sure Docker Desktop is running.
2. Build and start PostgreSQL, Redis, and the app in the background:
   ```powershell
   docker compose up --build -d
   ```
3. Open **http://localhost:8080/** and create a user account.

The API is available at **http://localhost:8080**, and health/metrics are available at `/actuator/health` and `/actuator/prometheus`.

To view container status or logs:
```powershell
docker compose ps
docker compose logs -f app
```

To stop the app and backing services:
```powershell
docker compose down
```

### Run the backend locally instead

If you prefer Maven for the backend, start just the data services with `docker compose up -d postgres redis`, then run `mvn spring-boot:run`. The same dashboard will be served at **http://localhost:8080/**.

The Compose stack publishes PostgreSQL on host port `5433` and Redis on host port `6380` (inside Compose they remain on their standard ports). The database is `scheduler` with local credentials `postgres`/`postgres`. Override `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`, `REDIS_HOST`, and `REDIS_PORT` as needed. Set `JWT_SECRET` to a private random value of at least 64 bytes before deploying anywhere beyond local development; HS512 rejects shorter keys.

The worker currently runs a built-in demo handler rather than arbitrary user-supplied code: ordinary jobs complete after a short simulated run, job names containing `fail` simulate failures, and names containing `timeout` simulate timeouts. Do not send executable code as job input.

### Run Tests

Run the unit tests with:
```powershell
mvn test
```
The Testcontainers integration test also runs when Docker is available.
