package com.scheduler.service;

import com.scheduler.model.*;
import com.scheduler.repository.AuditLogRepository;
import com.scheduler.repository.JobExecutionRepository;
import com.scheduler.repository.JobRepository;
import com.scheduler.repository.WorkerNodeRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
@Slf4j
public class HeartbeatService {

    @Autowired
    private WorkerNodeRepository workerNodeRepository;

    @Autowired
    private JobExecutionRepository jobExecutionRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private RedisQueueService redisQueueService;

    @Getter
    private String workerId;

    @PostConstruct
    public void init() {
        try {
            String hostName = InetAddress.getLocalHost().getHostName();
            this.workerId = hostName + "-" + UUID.randomUUID().toString().substring(0, 8);
        } catch (UnknownHostException e) {
            this.workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
        }
        registerNode();
    }

    @PreDestroy
    public void shutdown() {
        log.info("Shutting down worker node {}", workerId);
        deregisterNode();
    }

    @Transactional
    public void registerNode() {
        log.info("Registering worker node {}", workerId);
        WorkerNode node = WorkerNode.builder()
                .id(workerId)
                .status(WorkerStatus.ACTIVE)
                .lastHeartbeat(LocalDateTime.now())
                .build();
        workerNodeRepository.save(node);
    }

    @Transactional
    public void deregisterNode() {
        workerNodeRepository.findById(workerId).ifPresent(node -> {
            node.setStatus(WorkerStatus.INACTIVE);
            node.setLastHeartbeat(LocalDateTime.now());
            workerNodeRepository.save(node);
            log.info("Deregistered worker node {}", workerId);
        });
    }

    @Scheduled(fixedDelay = 5000) // Send heartbeat every 5 seconds
    @Transactional
    public void sendHeartbeat() {
        workerNodeRepository.findById(workerId).ifPresentOrElse(node -> {
            node.setLastHeartbeat(LocalDateTime.now());
            node.setStatus(WorkerStatus.ACTIVE);
            workerNodeRepository.save(node);
            log.trace("Heartbeat sent for worker node {}", workerId);
        }, this::registerNode);
    }

    @Scheduled(fixedDelay = 15000) // Check for dead workers every 15 seconds
    @Transactional
    public void monitorWorkers() {
        log.debug("Monitoring other worker nodes for failures...");
        LocalDateTime threshold = LocalDateTime.now().minusSeconds(30); // Dead if no heartbeat in 30 seconds
        
        List<WorkerNode> inactiveWorkers = workerNodeRepository.findInactiveWorkers(WorkerStatus.ACTIVE, threshold);
        
        for (WorkerNode worker : inactiveWorkers) {
            // Skip self just in case local clock is skewed or scheduler stalled temporarily
            if (worker.getId().equals(workerId)) {
                continue;
            }
            
            log.warn("Worker node {} has missed heartbeats. Marking as INACTIVE.", worker.getId());
            worker.setStatus(WorkerStatus.INACTIVE);
            workerNodeRepository.save(worker);

            // Recover jobs that were running on this dead worker
            recoverOrphanedJobs(worker.getId());
        }
    }

    private void recoverOrphanedJobs(String deadWorkerId) {
        log.info("Recovering orphaned jobs running on dead worker: {}", deadWorkerId);
        List<JobExecution> executions = jobExecutionRepository.findByWorkerId(deadWorkerId);
        
        for (JobExecution exec : executions) {
            if (exec.getStatus() == ExecutionStatus.RUNNING) {
                log.warn("Found orphaned job execution {} for job {} on worker {}", exec.getId(), exec.getJobId(), deadWorkerId);
                
                // Mark execution as FAILED
                exec.setStatus(ExecutionStatus.FAILED);
                exec.setCompletedAt(LocalDateTime.now());
                exec.setErrorMessage("Worker node died unexpectedly.");
                jobExecutionRepository.save(exec);
                
                // Get job and decide retry
                jobRepository.findById(exec.getJobId()).ifPresent(job -> {
                    // Update job status in database
                    log.info("Orphaned job {} status is current {}", job.getId(), job.getStatus());
                    
                    // Trigger retry mechanism or fail permanently
                    int nextAttempt = exec.getAttemptNumber() + 1;
                    if (nextAttempt <= job.getMaxRetries()) {
                        long backoffSeconds = calculateBackoff(nextAttempt);
                        log.info("Scheduling retry attempt {} for orphaned job {} in {} seconds", nextAttempt, job.getId(), backoffSeconds);
                        
                        // For recurring job, we don't delay the main job, we schedule a temporary retry job
                        if (job.getType() == JobType.RECURRING) {
                            scheduleRecurringRetry(job, nextAttempt, backoffSeconds);
                        } else {
                            // One time job retry
                            job.setStatus(JobStatus.RETRYING);
                            job.setRetryCount(nextAttempt - 1);
                            job.setScheduledAt(LocalDateTime.now(ZoneOffset.UTC).plusSeconds(backoffSeconds));
                            jobRepository.save(job);
                        }
                    } else {
                        job.setStatus(JobStatus.FAILED_PERMANENTLY);
                        jobRepository.save(job);
                        log.error("Orphaned job {} failed permanently (exhausted all {} retries)", job.getId(), job.getMaxRetries());
                    }
                    
                    auditLogRepository.save(AuditLog.builder()
                            .jobId(job.getId())
                            .action("NODE_CRASH_RECOVERY")
                            .performedBy("SYSTEM")
                            .details("Worker node " + deadWorkerId + " died. Recovered execution " + exec.getId())
                            .build());
                });
            }
        }
    }

    private long calculateBackoff(int attempt) {
        return switch (attempt) {
            case 1 -> 5;      // 5 sec
            case 2 -> 30;     // 30 sec
            default -> 120;   // 2 min
        };
    }

    private void scheduleRecurringRetry(Job parentJob, int nextAttempt, long backoffSeconds) {
        // Create a temporary one-time job representing the retry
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
        log.info("Created temporary retry job {} for parent recurring job {}", retryJob.getId(), parentJob.getId());
    }
}
