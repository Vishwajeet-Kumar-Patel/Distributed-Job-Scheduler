# Implementation Plan: Distributed Job Scheduler & Task Orchestration Platform

This document outlines the design, architecture, and step-by-step implementation plan for the Distributed Job Scheduler.

---

## 1. System Architecture

The platform uses a distributed worker architecture with a centralized relational database (PostgreSQL) for state persistence and a fast in-memory store (Redis) for coordination, locking, and priority queuing.

```mermaid
graph TD
    Client[Client / Dashboard] -->|REST APIs| REST[Spring Boot App / REST Controller]
    REST -->|JPA| DB[(PostgreSQL)]

    Scheduler[Scheduler Service] -->|SELECT FOR UPDATE SKIP LOCKED| DB
    Scheduler -->|Push Job ID| RedisQueue{Redis Priority Queues}

    RedisQueue -->|Pull/Execute| Workers[Worker Thread Pool]
    Workers -->|SETNX Lock| RedisLock[Redis Distributed Lock]
    Workers -->|Update Status| DB

    Heartbeat[Heartbeat Monitor] -->|Register / Keepalive| RedisWorkerRegistry[Redis Worker Registry]
```

### Key Components

1. **REST Controller & Security**: Exposes management APIs protected by JWT and role-based access control (Admin vs. User).
2. **Database (PostgreSQL)**: Holds source of truth for jobs, execution history, and audit logs.
3. **Scheduler Service (Poller)**: A cron-like poller running on all nodes. It polls PostgreSQL for due jobs and pending retries, marks them as `QUEUED` atomically using `FOR UPDATE SKIP LOCKED`, and routes them to Redis queues based on priority.
4. **Redis Queue Manager**: Manages priority queues using Redis Lists: `jobs:high`, `jobs:medium`, and `jobs:low`.
5. **Worker Daemon**: A component running on each node that subscribes to Redis queues via blocking pops (`BRPOP`), executes jobs concurrently with timeouts, and manages execution lifecycle.
6. **Distributed Lock Service**: Implements the Redis `SETNX` lock pattern to prevent concurrent execution of the same job by different workers.
7. **Heartbeat Service**: Registers and updates worker node status to detect node crashes and orphan jobs.

---

## 2. Database Design

### Schema Definitions

#### `users`
- `id` (BIGINT, Primary Key, Auto-increment)
- `username` (VARCHAR, Unique, Indexed)
- `password` (VARCHAR)
- `role` (VARCHAR: `ROLE_USER`, `ROLE_ADMIN`)
- `created_at` (TIMESTAMP)

#### `jobs`
- `id` (BIGINT, Primary Key, Auto-increment)
- `name` (VARCHAR, Indexed)
- `type` (VARCHAR: `ONETIME`, `RECURRING`)
- `status` (VARCHAR: `PENDING`, `QUEUED`, `RUNNING`, `SUCCESS`, `FAILED`, `FAILED_PERMANENTLY`)
- `priority` (VARCHAR: `HIGH`, `MEDIUM`, `LOW`)
- `retry_count` (INT)
- `max_retries` (INT)
- `timeout` (INT, in seconds)
- `cron_expression` (VARCHAR, nullable)
- `scheduled_at` (TIMESTAMP, Indexed)
- `created_at` (TIMESTAMP)
- `updated_at` (TIMESTAMP)
- `user_id` (BIGINT, Foreign Key to `users`)

#### `job_executions`
- `id` (BIGINT, Primary Key, Auto-increment)
- `job_id` (BIGINT, Foreign Key to `jobs`, Indexed)
- `status` (VARCHAR: `QUEUED`, `RUNNING`, `SUCCESS`, `FAILED`)
- `worker_id` (VARCHAR)
- `started_at` (TIMESTAMP)
- `completed_at` (TIMESTAMP, nullable)
- `error_message` (TEXT, nullable)
- `attempt_number` (INT)
- `scheduled_at` (TIMESTAMP, Indexed) - Used to poll pending retries

#### `worker_nodes`
- `id` (VARCHAR, Primary Key) - UUID or host name
- `status` (VARCHAR: `ACTIVE`, `INACTIVE`)
- `last_heartbeat` (TIMESTAMP, Indexed)
- `created_at` (TIMESTAMP)

#### `audit_logs`
- `id` (BIGINT, Primary Key, Auto-increment)
- `job_id` (BIGINT, Foreign Key to `jobs`, Indexed)
- `action` (VARCHAR)
- `performed_by` (VARCHAR)
- `timestamp` (TIMESTAMP)
- `details` (TEXT)

---

## 3. Core Mechanics

### Distributed Scheduling
To avoid multiple scheduling instances polling and queueing the same job:
- The scheduler runs a cron every second.
- It queries the database using a JPQL query that translates to:
  ```sql
  SELECT * FROM jobs
  WHERE status = 'PENDING' AND scheduled_at <= NOW()
  LIMIT 50
  FOR UPDATE SKIP LOCKED;
  ```
- Any rows returned are immediately transitioned to `QUEUED` in PostgreSQL and pushed to Redis. This prevents race conditions natively.
- For recurring jobs:
  - The scheduler computes the next execution time using `CronExpression`.
  - It updates the job's `scheduled_at` to the next execution time and resets its status to `PENDING`.
  - It creates a new `JobExecution` with status `QUEUED` and pushes the `JobExecution` ID to the Redis priority queue.

### Priority Queues in Redis
- High, Medium, and Low priority jobs are pushed to:
  - `jobs:high`
  - `jobs:medium`
  - `jobs:low`
- Worker threads poll these queues using:
  ```redis
  BRPOP jobs:high jobs:medium jobs:low 0
  ```
- This ensures high priority jobs are processed first, and the polling is non-blocking (efficient CPU usage).

### Distributed Locking
- Before executing a job, a worker acquires a lock in Redis:
  ```redis
  SET lock:job:{jobId} {workerId} NX PX {timeout_ms}
  ```
- If the lock acquisition fails, the worker skips the execution (handles potential double-queueing).
- The lock is released upon job completion or failure.

### Job Timeout Handling
- The job execution is submitted to a local `ExecutorService`.
- The worker waits for the job execution using a timeout:
  ```java
  Future<?> future = executorService.submit(task);
  try {
      future.get(timeout, TimeUnit.SECONDS);
  } catch (TimeoutException e) {
      future.cancel(true); // Terminate execution
      // Handle timeout (fail and trigger retry)
  }
  ```

### Retry with Exponential Backoff
- If a job execution fails, we check `attempt_number < max_retries`.
- If true:
  - Calculate backoff delay: `5s * 2^(attempt - 1)` up to a max (e.g., attempt 1 = 5s, attempt 2 = 30s, attempt 3 = 120s).
  - Create a new `JobExecution` record with status `PENDING`, `attempt_number` = `attempt_number + 1`, and `scheduled_at` = `now() + backoff`.
  - The scheduler will poll for pending executions whose `scheduled_at <= NOW()` and queue them.
- If false:
  - Set job/execution status to `FAILED_PERMANENTLY`.

---

## 4. User Review Required

> [!IMPORTANT]
> **Authentication Flow**: Users need to register and log in to receive a JWT. The JWT must be supplied in the `Authorization: Bearer <token>` header for all `/jobs` and dashboard APIs.
>
> **Admin Actions**: Only users with `ROLE_ADMIN` can trigger manual retries via `POST /retry/{jobId}`, delete jobs via `DELETE /jobs/{jobId}`, and list all jobs in the system. Regular users can only interact with jobs they created.

---

## 5. Proposed Changes

We will create a multi-package Spring Boot project:

### Dependencies (`pom.xml`)
- `spring-boot-starter-web`
- `spring-boot-starter-security`
- `spring-boot-starter-data-jpa`
- `spring-boot-starter-data-redis`
- `spring-boot-starter-actuator`
- `micrometer-registry-prometheus`
- `io.jsonwebtoken:jjwt-api`, `jjwt-impl`, `jjwt-jackson` (for JWT)
- `org.postgresql:postgresql`
- `org.projectlombok:lombok`
- `org.springframework.boot:spring-boot-starter-test`
- `org.testcontainers:postgresql`, `org.testcontainers:junit-jupiter`

### Main Application
- [NEW] [pom.xml](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/pom.xml)
- [NEW] [application.yml](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/resources/application.yml)
- [NEW] [schema.sql](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/resources/schema.sql)
- [NEW] [SchedulerApplication.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/SchedulerApplication.java)

### Security Layer
- [NEW] [JwtTokenProvider.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/security/JwtTokenProvider.java)
- [NEW] [JwtAuthenticationFilter.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/security/JwtAuthenticationFilter.java)
- [NEW] [SecurityConfig.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/security/SecurityConfig.java)
- [NEW] [CustomUserDetailsService.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/security/CustomUserDetailsService.java)

### Core Engine
- [NEW] [RedisQueueService.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/service/RedisQueueService.java)
- [NEW] [RedisLockService.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/service/RedisLockService.java)
- [NEW] [JobPollingScheduler.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/service/JobPollingScheduler.java)
- [NEW] [WorkerDaemon.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/service/WorkerDaemon.java)
- [NEW] [HeartbeatService.java](file:///c:/Users/vishw/OneDrive/Desktop/Distributed%20Job%20Scheduler/src/main/java/com/scheduler/service/HeartbeatService.java)

---

## 6. Verification Plan

### Automated Tests
- **Unit Tests**:
  - `JobPollingSchedulerTest`: Verifies fetching due jobs and pushing to queues.
  - `WorkerDaemonTest`: Verifies concurrent job execution, locks, timeouts, and retries.
  - `JwtTokenProviderTest`: Verifies token generation and validation.
- **Integration Tests (using Testcontainers)**:
  - `SchedulerWorkflowIntegrationTest`: Spins up local PostgreSQL and Redis containers, schedules a one-time job, starts a worker daemon, and verifies the job changes state to SUCCESS.
  - Runs with `mvn clean test`.

### Manual Verification
- We will set up a local `docker-compose.yml` to spin up PostgreSQL and Redis.
- We will run the application locally and use `curl` requests (or a Postman collection) to verify:
  1. Registering user and admin.
  2. Logging in and obtaining JWT.
  3. Creating high, medium, and low priority jobs.
  4. Monitoring status changes in DB.
  5. Actuator prometheus endpoints.
