package com.scheduler.controller;

import com.scheduler.dto.*;
import com.scheduler.model.*;
import com.scheduler.repository.*;
import com.scheduler.service.MetricsService;
import com.scheduler.service.RedisQueueService;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/jobs")
@Slf4j
public class JobController {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobExecutionRepository jobExecutionRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WorkerNodeRepository workerNodeRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private RedisQueueService redisQueueService;

    @Autowired
    private MetricsService metricsService;

    private User getCurrentUser() {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("Current user not found"));
    }

    private boolean isAdmin(User user) {
        return "ROLE_ADMIN".equals(user.getRole());
    }

    private void checkJobAccess(Job job, User currentUser) {
        if (!isAdmin(currentUser) && !job.getUser().getId().equals(currentUser.getId())) {
            throw new org.springframework.security.access.AccessDeniedException("You do not have access to this job");
        }
    }

    @PostMapping
    public ResponseEntity<?> createJob(@Valid @RequestBody JobRequest request) {
        User currentUser = getCurrentUser();

        // Validation for Cron Expression
        if (request.getType() == JobType.RECURRING) {
            String cron = request.getCronExpression();
            if (cron == null || cron.trim().isEmpty() || !CronExpression.isValidExpression(cron)) {
                return ResponseEntity.badRequest().body("A valid cron expression is required for recurring jobs.");
            }
        }

        LocalDateTime scheduledAt = request.getScheduleTime();
        if (request.getType() == JobType.RECURRING) {
            CronExpression cron = CronExpression.parse(request.getCronExpression());
            scheduledAt = cron.next(LocalDateTime.now(ZoneOffset.UTC));
        } else if (scheduledAt == null) {
            // Default to running immediately for one-time jobs if not specified
            scheduledAt = LocalDateTime.now(ZoneOffset.UTC);
        }

        Job job = Job.builder()
                .name(request.getName())
                .type(request.getType())
                .status(JobStatus.PENDING)
                .priority(request.getPriority())
                .retryCount(0)
                .maxRetries(request.getRetryCount() != null ? request.getRetryCount() : 3)
                .timeout(request.getTimeout() != null ? request.getTimeout() : 60)
                .cronExpression(request.getCronExpression())
                .scheduledAt(scheduledAt)
                .user(currentUser)
                .build();

        Job savedJob = jobRepository.save(job);
        metricsService.incrementTotalJobs();

        auditLogRepository.save(AuditLog.builder()
                .jobId(savedJob.getId())
                .action("JOB_CREATED")
                .performedBy(currentUser.getUsername())
                .details(String.format("Created job '%s' with type %s and priority %s. First scheduled run: %s", 
                        savedJob.getName(), savedJob.getType(), savedJob.getPriority(), savedJob.getScheduledAt()))
                .build());

        return ResponseEntity.status(HttpStatus.CREATED).body(mapToResponse(savedJob));
    }

    @GetMapping
    public ResponseEntity<List<JobResponse>> getAllJobs() {
        User currentUser = getCurrentUser();
        List<Job> jobs;

        if (isAdmin(currentUser)) {
            jobs = jobRepository.findAll();
        } else {
            jobs = jobRepository.findByUser(currentUser);
        }

        List<JobResponse> responses = jobs.stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());

        return ResponseEntity.ok(responses);
    }

    @GetMapping("/{id}")
    public ResponseEntity<JobDetailResponse> getJobById(@PathVariable Long id) {
        User currentUser = getCurrentUser();
        Job job = jobRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Job not found with ID: " + id));

        checkJobAccess(job, currentUser);

        List<JobExecution> executions = jobExecutionRepository.findByJobId(id);

        JobDetailResponse response = JobDetailResponse.builder()
                .job(mapToResponse(job))
                .executions(executions)
                .build();

        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteJob(@PathVariable Long id) {
        User currentUser = getCurrentUser();
        Job job = jobRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Job not found with ID: " + id));

        checkJobAccess(job, currentUser);

        jobRepository.delete(job);

        auditLogRepository.save(AuditLog.builder()
                .jobId(null) // Job is deleted, so reference is null
                .action("JOB_DELETED")
                .performedBy(currentUser.getUsername())
                .details(String.format("Deleted job ID: %d, Name: %s", id, job.getName()))
                .build());

        return ResponseEntity.ok("Job deleted successfully");
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Long>> getJobsStatusSummary() {
        User currentUser = getCurrentUser();
        List<Object[]> results;
        
        // Dynamic summary
        Map<String, Long> summary = new HashMap<>();
        // Pre-fill statuses with 0
        for (JobStatus status : JobStatus.values()) {
            summary.put(status.name(), 0L);
        }

        List<Job> jobs;
        if (isAdmin(currentUser)) {
            jobs = jobRepository.findAll();
        } else {
            jobs = jobRepository.findByUser(currentUser);
        }

        for (Job job : jobs) {
            String status = job.getStatus().name();
            summary.put(status, summary.get(status) + 1);
        }

        return ResponseEntity.ok(summary);
    }

    @GetMapping("/metrics")
    public ResponseEntity<MetricsResponse> getMetrics() {
        long total = jobRepository.count();
        long running = jobRepository.findByStatus(JobStatus.RUNNING).size();
        
        long successExecutions = jobExecutionRepository.findAll().stream()
                .filter(e -> e.getStatus() == ExecutionStatus.SUCCESS)
                .count();
        long failedExecutions = jobExecutionRepository.findAll().stream()
                .filter(e -> e.getStatus() == ExecutionStatus.FAILED)
                .count();
        
        double successRate = 100.0;
        long totalExecutions = successExecutions + failedExecutions;
        if (totalExecutions > 0) {
            successRate = ((double) successExecutions / totalExecutions) * 100.0;
        }

        MetricsResponse response = MetricsResponse.builder()
                .totalJobs(total)
                .runningJobs(running)
                .failedJobs(failedExecutions)
                .successRate(successRate)
                .highPriorityQueueLength(redisQueueService.getQueueLength(JobPriority.HIGH))
                .mediumPriorityQueueLength(redisQueueService.getQueueLength(JobPriority.MEDIUM))
                .lowPriorityQueueLength(redisQueueService.getQueueLength(JobPriority.LOW))
                .activeWorkers(workerNodeRepository.findByStatus(WorkerStatus.ACTIVE).size())
                .build();

        return ResponseEntity.ok(response);
    }

    @GetMapping("/workers")
    public ResponseEntity<List<WorkerNodeResponse>> getWorkers() {
        List<WorkerNode> nodes = workerNodeRepository.findAll();
        List<WorkerNodeResponse> responses = nodes.stream()
                .map(node -> WorkerNodeResponse.builder()
                        .id(node.getId())
                        .status(node.getStatus())
                        .lastHeartbeat(node.getLastHeartbeat())
                        .createdAt(node.getCreatedAt())
                        .build())
                .collect(Collectors.toList());

        return ResponseEntity.ok(responses);
    }

    @GetMapping("/failed-jobs")
    public ResponseEntity<List<JobExecution>> getFailedJobs() {
        User currentUser = getCurrentUser();
        List<JobExecution> failedExecutions = jobExecutionRepository.findAll().stream()
                .filter(e -> e.getStatus() == ExecutionStatus.FAILED)
                .collect(Collectors.toList());

        // Filter out executions that do not belong to current user, unless Admin
        if (!isAdmin(currentUser)) {
            List<Long> myJobIds = jobRepository.findByUser(currentUser).stream()
                    .map(Job::getId)
                    .toList();
            failedExecutions = failedExecutions.stream()
                    .filter(e -> myJobIds.contains(e.getJobId()))
                    .collect(Collectors.toList());
        }

        return ResponseEntity.ok(failedExecutions);
    }

    @PostMapping("/retry/{jobId}")
    @PreAuthorize("hasRole('ROLE_ADMIN')")
    public ResponseEntity<?> retryJob(@PathVariable Long jobId) {
        User currentUser = getCurrentUser();
        
        Job job = jobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Job not found with ID: " + jobId));

        // For retrying: reset status, attempt count, and run time
        job.setStatus(JobStatus.PENDING);
        job.setRetryCount(0); // Reset retry counts
        job.setScheduledAt(LocalDateTime.now(ZoneOffset.UTC)); // Set to run immediately
        jobRepository.save(job);

        auditLogRepository.save(AuditLog.builder()
                .jobId(job.getId())
                .action("MANUAL_RETRY")
                .performedBy(currentUser.getUsername())
                .details("Admin triggered manual job retry execution.")
                .build());

        log.info("Admin {} manually queued retry for job ID {}", currentUser.getUsername(), jobId);

        return ResponseEntity.ok(mapToResponse(job));
    }

    private JobResponse mapToResponse(Job job) {
        return JobResponse.builder()
                .id(job.getId())
                .name(job.getName())
                .type(job.getType())
                .status(job.getStatus())
                .priority(job.getPriority())
                .retryCount(job.getRetryCount())
                .maxRetries(job.getMaxRetries())
                .timeout(job.getTimeout())
                .cronExpression(job.getCronExpression())
                .scheduledAt(job.getScheduledAt())
                .createdAt(job.getCreatedAt())
                .updatedAt(job.getUpdatedAt())
                .ownerUsername(job.getUser() != null ? job.getUser().getUsername() : null)
                .build();
    }
}
