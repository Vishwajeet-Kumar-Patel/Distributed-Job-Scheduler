package com.scheduler.service;

import com.scheduler.dto.QueuePayload;
import com.scheduler.model.*;
import com.scheduler.repository.AuditLogRepository;
import com.scheduler.repository.JobExecutionRepository;
import com.scheduler.repository.JobRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.*;

@Service
@Slf4j
public class WorkerDaemon {

    @Autowired
    private RedisQueueService redisQueueService;

    @Autowired
    private RedisLockService redisLockService;

    @Autowired
    private HeartbeatService heartbeatService;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobExecutionRepository jobExecutionRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private MetricsService metricsService;

    private final ExecutorService coordinatorExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "worker-coordinator");
        t.setDaemon(true);
        return t;
    });

    // Thread pool to run the execution lifecycle (acquiring locks, updates, waiting on timeout)
    private final ExecutorService workerExecutor = new ThreadPoolExecutor(
            10, 20, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(100),
            r -> {
                Thread t = new Thread(r, "worker-thread");
                t.setDaemon(true);
                return t;
            }
    );

    // Thread pool to execute the actual job logic (simulating task execution)
    private final ExecutorService taskExecutionExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "task-execution-thread");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    @EventListener(ApplicationReadyEvent.class)
    public void startCoordinator() {
        log.info("Starting worker daemon coordinator on node {}", heartbeatService.getWorkerId());
        coordinatorExecutor.submit(this::pollLoop);
    }

    @PreDestroy
    public void stop() {
        log.info("Stopping worker daemon...");
        running = false;
        coordinatorExecutor.shutdownNow();
        workerExecutor.shutdown();
        taskExecutionExecutor.shutdown();
        try {
            if (!workerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                workerExecutor.shutdownNow();
            }
            if (!taskExecutionExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                taskExecutionExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            workerExecutor.shutdownNow();
            taskExecutionExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void pollLoop() {
        while (running) {
            try {
                // Blocking pop with a 5-second timeout
                QueuePayload payload = redisQueueService.popJob(5);
                if (payload != null) {
                    log.info("Popped work payload: {} from queue: {}", payload, payload.getQueueName());
                    workerExecutor.submit(() -> processPayload(payload));
                }
            } catch (Exception e) {
                if (running) {
                    log.error("Error in worker daemon poll loop", e);
                    try {
                        Thread.sleep(1000); // Backoff on error
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    private void processPayload(QueuePayload payload) {
        String lockKey = "lock:job:" + payload.getJobId();
        String workerId = heartbeatService.getWorkerId();
        
        // Use job timeout + 10 seconds as lock expiration
        long lockExpireSeconds = 60; // default
        
        Job job = fetchJob(payload.getJobId());
        if (job != null) {
            lockExpireSeconds = job.getTimeout() + 10L;
        }

        // 1. Acquire Distributed Lock
        boolean acquired = redisLockService.acquireLock(lockKey, workerId, lockExpireSeconds);
        if (!acquired) {
            log.warn("Could not acquire lock for job ID {}. Skipping duplicate execution.", payload.getJobId());
            return;
        }

        try {
            // 2. Initialize Execution State
            executeJobLifecycle(payload, job, lockKey, workerId);
        } finally {
            // 3. Release Lock
            redisLockService.releaseLock(lockKey, workerId);
        }
    }

    private void executeJobLifecycle(QueuePayload payload, Job job, String lockKey, String workerId) {
        if (job == null) {
            log.error("Job with ID {} not found in database.", payload.getJobId());
            updateExecutionStateDirectly(payload.getExecutionId(), ExecutionStatus.FAILED, "Job configuration missing.");
            return;
        }

        // Update Job & JobExecution to RUNNING
        JobExecution execution = startExecution(payload.getExecutionId(), workerId);
        if (execution == null) {
            return;
        }

        log.info("Starting execution of job {} (Execution ID: {})", job.getName(), execution.getId());

        // Submit the actual task execution to the cached thread pool
        Future<?> taskFuture = taskExecutionExecutor.submit(() -> runSimulatedJobLogic(job));

        String errorMessage = null;
        boolean success = false;

        try {
            // Wait for execution with timeout
            taskFuture.get(job.getTimeout(), TimeUnit.SECONDS);
            success = true;
        } catch (TimeoutException e) {
            log.warn("Job {} timed out after {} seconds", job.getName(), job.getTimeout());
            taskFuture.cancel(true); // Attempt to interrupt the running task
            errorMessage = "Job execution timed out after " + job.getTimeout() + " seconds.";
        } catch (ExecutionException e) {
            log.error("Job {} execution failed with exception", job.getName(), e.getCause());
            errorMessage = "Execution failed: " + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (InterruptedException e) {
            log.error("Job {} execution was interrupted", job.getName(), e);
            errorMessage = "Execution interrupted: " + e.getMessage();
            Thread.currentThread().interrupt();
        }

        // Post-execution state handling
        if (success) {
            completeExecutionSuccess(job, execution);
        } else {
            completeExecutionFailure(job, execution, errorMessage);
        }
    }

    private Job fetchJob(Long jobId) {
        try {
            return jobRepository.findById(jobId).orElse(null);
        } catch (Exception e) {
            log.error("Error fetching job {}", jobId, e);
            return null;
        }
    }

    @Transactional
    public JobExecution startExecution(Long executionId, String workerId) {
        try {
            JobExecution execution = jobExecutionRepository.findById(executionId).orElse(null);
            if (execution == null) {
                log.error("Execution record {} not found", executionId);
                return null;
            }

            execution.setStatus(ExecutionStatus.RUNNING);
            execution.setWorkerId(workerId);
            execution.setStartedAt(LocalDateTime.now());
            jobExecutionRepository.save(execution);

            Job job = jobRepository.findById(execution.getJobId()).orElse(null);
            if (job != null && job.getType() == JobType.ONETIME) {
                job.setStatus(JobStatus.RUNNING);
                jobRepository.save(job);
            }

            return execution;
        } catch (Exception e) {
            log.error("Failed to start execution {}", executionId, e);
            return null;
        }
    }

    @Transactional
    public void completeExecutionSuccess(Job job, JobExecution execution) {
        execution.setStatus(ExecutionStatus.SUCCESS);
        execution.setCompletedAt(LocalDateTime.now());
        jobExecutionRepository.save(execution);

        long durationMs = Duration.between(execution.getStartedAt(), execution.getCompletedAt()).toMillis();
        metricsService.incrementSuccessJobs();
        metricsService.recordExecutionTime(durationMs);

        if (job.getType() == JobType.ONETIME) {
            job.setStatus(JobStatus.SUCCESS);
            jobRepository.save(job);
        }

        auditLogRepository.save(AuditLog.builder()
                .jobId(job.getId())
                .action("JOB_SUCCESS")
                .performedBy("SYSTEM")
                .details(String.format("Job execution %d completed successfully.", execution.getId()))
                .build());
        
        log.info("Job {} (Execution: {}) completed successfully.", job.getName(), execution.getId());
    }

    @Transactional
    public void completeExecutionFailure(Job job, JobExecution execution, String errorMessage) {
        execution.setStatus(ExecutionStatus.FAILED);
        execution.setCompletedAt(LocalDateTime.now());
        execution.setErrorMessage(errorMessage);
        jobExecutionRepository.save(execution);

        long durationMs = Duration.between(execution.getStartedAt(), execution.getCompletedAt()).toMillis();
        metricsService.incrementFailedJobs();
        metricsService.recordExecutionTime(durationMs);

        int nextAttempt = execution.getAttemptNumber() + 1;
        boolean retryScheduled = false;

        if (nextAttempt <= job.getMaxRetries()) {
            long backoffSeconds = calculateBackoff(nextAttempt);
            retryScheduled = true;

            if (job.getType() == JobType.ONETIME) {
                job.setStatus(JobStatus.RETRYING);
                job.setRetryCount(nextAttempt - 1);
                job.setScheduledAt(LocalDateTime.now(ZoneOffset.UTC).plusSeconds(backoffSeconds));
                jobRepository.save(job);
            } else {
                // For recurring jobs, we do not delay the main schedule.
                // Instead, we schedule a temporary one-time retry job.
                scheduleRecurringRetry(job, nextAttempt, backoffSeconds);
            }

            auditLogRepository.save(AuditLog.builder()
                    .jobId(job.getId())
                    .action("JOB_RETRY_SCHEDULED")
                    .performedBy("SYSTEM")
                    .details(String.format("Execution %d failed. Scheduled retry attempt %d in %d seconds. Error: %s", 
                            execution.getId(), nextAttempt, backoffSeconds, errorMessage))
                    .build());
        } else {
            if (job.getType() == JobType.ONETIME) {
                job.setStatus(JobStatus.FAILED_PERMANENTLY);
                jobRepository.save(job);
            }

            auditLogRepository.save(AuditLog.builder()
                    .jobId(job.getId())
                    .action("JOB_FAILED_PERMANENTLY")
                    .performedBy("SYSTEM")
                    .details(String.format("Execution %d failed permanently after exhausting all retries. Error: %s", 
                            execution.getId(), errorMessage))
                    .build());
        }

        log.error("Job {} (Execution: {}) failed. Retry Scheduled: {}. Error: {}", 
                job.getName(), execution.getId(), retryScheduled, errorMessage);
    }

    private void scheduleRecurringRetry(Job parentJob, int nextAttempt, long backoffSeconds) {
        Job retryJob = Job.builder()
                .name("Retry: " + parentJob.getName())
                .type(JobType.ONETIME)
                .status(JobStatus.PENDING)
                .priority(parentJob.getPriority())
                .retryCount(nextAttempt - 1)
                .maxRetries(parentJob.getMaxRetries())
                .timeout(parentJob.getTimeout())
                .scheduledAt(LocalDateTime.now(ZoneOffset.UTC).plusSeconds(backoffSeconds))
                .user(parentJob.getUser())
                .build();
        
        jobRepository.save(retryJob);
        log.info("Scheduled retry job {} for parent recurring job {}", retryJob.getId(), parentJob.getId());
    }

    @Transactional
    public void updateExecutionStateDirectly(Long executionId, ExecutionStatus status, String errorMessage) {
        jobExecutionRepository.findById(executionId).ifPresent(execution -> {
            execution.setStatus(status);
            execution.setCompletedAt(LocalDateTime.now());
            execution.setErrorMessage(errorMessage);
            jobExecutionRepository.save(execution);
        });
    }

    private long calculateBackoff(int attempt) {
        return switch (attempt) {
            case 2 -> 5;      // Attempt 1 -> 5s (nextAttempt is 2)
            case 3 -> 30;     // Attempt 2 -> 30s (nextAttempt is 3)
            default -> 120;   // Attempt 3 -> 120s (nextAttempt is 4+)
        };
    }

    private void runSimulatedJobLogic(Job job) {
        String name = job.getName().toLowerCase();
        int runTimeMs = 2000; // Default execution time simulation is 2 seconds
        
        log.info("Running simulated job logic for job ID {} ('{}')", job.getId(), job.getName());

        if (name.contains("fail")) {
            // Simulate task failure
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Task interrupted", e);
            }
            throw new RuntimeException("Simulated job failure (due to 'fail' in name)");
        }

        if (name.contains("timeout")) {
            // Simulate execution taking longer than timeout
            runTimeMs = (job.getTimeout() + 5) * 1000;
        }

        try {
            Thread.sleep(runTimeMs);
        } catch (InterruptedException e) {
            log.info("Task for job ID {} was interrupted (timed out or stopped)", job.getId());
            Thread.currentThread().interrupt();
            throw new RuntimeException("Task interrupted", e);
        }
        log.info("Simulated job logic completed for job ID {}", job.getId());
    }
}
