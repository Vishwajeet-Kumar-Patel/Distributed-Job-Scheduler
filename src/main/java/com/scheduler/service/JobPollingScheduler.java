package com.scheduler.service;

import com.scheduler.model.*;
import com.scheduler.repository.AuditLogRepository;
import com.scheduler.repository.JobExecutionRepository;
import com.scheduler.repository.JobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Service
@Slf4j
public class JobPollingScheduler {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobExecutionRepository jobExecutionRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private RedisQueueService redisQueueService;

    @Scheduled(fixedDelay = 1000) // Poll every second
    @Transactional
    public void pollAndQueueJobs() {
        log.trace("Polling for due jobs...");
        try {
            // Process due jobs in batches of 50
            processDueBatch();
        } catch (Exception e) {
            log.error("Error during polling batch execution", e);
        }
    }

    @Transactional
    public void processDueBatch() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // SELECT FOR UPDATE SKIP LOCKED
        List<Job> dueJobs = jobRepository.findDueJobs(JobStatus.PENDING, now, PageRequest.of(0, 50));
        
        // Also look for RETRYING jobs
        List<Job> retryingJobs = jobRepository.findDueJobs(JobStatus.RETRYING, now, PageRequest.of(0, 50));
        
        dueJobs.addAll(retryingJobs);

        if (!dueJobs.isEmpty()) {
            log.info("Found {} due jobs to execute", dueJobs.size());
        }

        for (Job job : dueJobs) {
            try {
                if (job.getType() == JobType.ONETIME) {
                    queueOneTimeJob(job);
                } else if (job.getType() == JobType.RECURRING) {
                    queueRecurringJob(job);
                }
            } catch (Exception e) {
                log.error("Failed to queue job ID {}", job.getId(), e);
            }
        }
    }

    private void queueOneTimeJob(Job job) {
        // Mark job status as QUEUED
        job.setStatus(JobStatus.QUEUED);
        jobRepository.save(job);

        // Create execution record
        JobExecution execution = JobExecution.builder()
                .jobId(job.getId())
                .status(ExecutionStatus.QUEUED)
                .workerId("pending")
                .startedAt(LocalDateTime.now())
                .attemptNumber(job.getRetryCount() + 1)
                .scheduledAt(job.getScheduledAt())
                .build();

        jobExecutionRepository.save(execution);

        // Push to Redis Queue
        redisQueueService.pushJob(job.getId(), execution.getId(), job.getPriority());

        // Audit log
        auditLogRepository.save(AuditLog.builder()
                .jobId(job.getId())
                .action("JOB_QUEUED")
                .performedBy("SYSTEM")
                .details(String.format("One-time job queued. Execution ID: %d, Attempt: %d", 
                        execution.getId(), execution.getAttemptNumber()))
                .build());
    }

    private void queueRecurringJob(Job job) {
        String cronExpr = job.getCronExpression();
        if (cronExpr == null || cronExpr.trim().isEmpty()) {
            log.error("Cron expression is empty for recurring job ID {}", job.getId());
            failJobPermanently(job, "Missing cron expression for recurring job.");
            return;
        }

        LocalDateTime nextExecutionTime;
        try {
            CronExpression expression = CronExpression.parse(cronExpr);
            nextExecutionTime = expression.next(LocalDateTime.now(ZoneOffset.UTC));
            if (nextExecutionTime == null) {
                throw new IllegalArgumentException("Cron expression will never fire again");
            }
        } catch (Exception e) {
            log.error("Invalid cron expression '{}' for job ID {}", cronExpr, job.getId(), e);
            failJobPermanently(job, "Invalid cron expression: " + e.getMessage());
            return;
        }

        // Store current scheduled run time to assign to this execution run
        LocalDateTime currentScheduledTime = job.getScheduledAt();

        // Update main job entity: calculate and schedule next run, keep status as PENDING
        job.setScheduledAt(nextExecutionTime);
        job.setStatus(JobStatus.PENDING);
        jobRepository.save(job);

        // Create execution record for this occurrence
        JobExecution execution = JobExecution.builder()
                .jobId(job.getId())
                .status(ExecutionStatus.QUEUED)
                .workerId("pending")
                .startedAt(LocalDateTime.now())
                .attemptNumber(1) // Recurring job runs always start as attempt 1 for their specific run
                .scheduledAt(currentScheduledTime)
                .build();

        jobExecutionRepository.save(execution);

        // Push to Redis Queue
        redisQueueService.pushJob(job.getId(), execution.getId(), job.getPriority());

        // Audit log
        auditLogRepository.save(AuditLog.builder()
                .jobId(job.getId())
                .action("JOB_QUEUED")
                .performedBy("SYSTEM")
                .details(String.format("Recurring job occurrence queued. Execution ID: %d. Next scheduled occurrence: %s", 
                        execution.getId(), nextExecutionTime))
                .build());
    }

    private void failJobPermanently(Job job, String details) {
        job.setStatus(JobStatus.FAILED_PERMANENTLY);
        jobRepository.save(job);

        auditLogRepository.save(AuditLog.builder()
                .jobId(job.getId())
                .action("JOB_FAILED_PERMANENTLY")
                .performedBy("SYSTEM")
                .details(details)
                .build());
    }
}
