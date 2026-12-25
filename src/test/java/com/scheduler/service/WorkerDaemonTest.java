package com.scheduler.service;

import com.scheduler.model.*;
import com.scheduler.repository.AuditLogRepository;
import com.scheduler.repository.JobExecutionRepository;
import com.scheduler.repository.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class WorkerDaemonTest {

    @Mock
    private JobRepository jobRepository;

    @Mock
    private JobExecutionRepository jobExecutionRepository;

    @Mock
    private AuditLogRepository auditLogRepository;

    @Mock
    private MetricsService metricsService;

    @InjectMocks
    private WorkerDaemon workerDaemon;

    @BeforeEach
    public void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    public void testCompleteExecutionSuccess() {
        // Arrange
        Job job = Job.builder()
                .id(1L)
                .name("Test Success Job")
                .type(JobType.ONETIME)
                .status(JobStatus.RUNNING)
                .build();
        
        JobExecution execution = JobExecution.builder()
                .id(100L)
                .jobId(1L)
                .status(ExecutionStatus.RUNNING)
                .startedAt(LocalDateTime.now().minusSeconds(10))
                .build();

        // Act
        workerDaemon.completeExecutionSuccess(job, execution);

        // Assert
        assertEquals(ExecutionStatus.SUCCESS, execution.getStatus());
        assertEquals(JobStatus.SUCCESS, job.getStatus());
        verify(jobExecutionRepository, times(1)).save(execution);
        verify(jobRepository, times(1)).save(job);
        verify(metricsService, times(1)).incrementSuccessJobs();
        verify(metricsService, times(1)).recordExecutionTime(anyLong());
        verify(auditLogRepository, times(1)).save(any(AuditLog.class));
    }

    @Test
    public void testCompleteExecutionFailureWithRetry() {
        // Arrange
        Job job = Job.builder()
                .id(2L)
                .name("Test Failure Job")
                .type(JobType.ONETIME)
                .status(JobStatus.RUNNING)
                .retryCount(0)
                .maxRetries(3)
                .build();
        
        JobExecution execution = JobExecution.builder()
                .id(200L)
                .jobId(2L)
                .status(ExecutionStatus.RUNNING)
                .attemptNumber(1) // first run
                .startedAt(LocalDateTime.now().minusSeconds(5))
                .build();

        // Act
        workerDaemon.completeExecutionFailure(job, execution, "Simulated Error");

        // Assert
        assertEquals(ExecutionStatus.FAILED, execution.getStatus());
        assertEquals(JobStatus.RETRYING, job.getStatus());
        assertEquals(1, job.getRetryCount()); // attempt 1 completed, now retryCount = 1
        assertTrue(job.getScheduledAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))); // retry time is in future (e.g. 5 seconds backoff)

        verify(jobExecutionRepository, times(1)).save(execution);
        verify(jobRepository, times(1)).save(job);
        verify(metricsService, times(1)).incrementFailedJobs();
        verify(metricsService, times(1)).recordExecutionTime(anyLong());
        verify(auditLogRepository, times(1)).save(any(AuditLog.class));
    }

    @Test
    public void testCompleteExecutionFailureNoMoreRetries() {
        // Arrange
        Job job = Job.builder()
                .id(3L)
                .name("Test Perm Fail Job")
                .type(JobType.ONETIME)
                .status(JobStatus.RUNNING)
                .retryCount(2)
                .maxRetries(2)
                .build();
        
        JobExecution execution = JobExecution.builder()
                .id(300L)
                .jobId(3L)
                .status(ExecutionStatus.RUNNING)
                .attemptNumber(3) // attempt 3 is being completed (retry count 2 + 1)
                .startedAt(LocalDateTime.now().minusSeconds(5))
                .build();

        // Act
        workerDaemon.completeExecutionFailure(job, execution, "Exhausted retries");

        // Assert
        assertEquals(ExecutionStatus.FAILED, execution.getStatus());
        assertEquals(JobStatus.FAILED_PERMANENTLY, job.getStatus());

        verify(jobExecutionRepository, times(1)).save(execution);
        verify(jobRepository, times(1)).save(job);
        verify(metricsService, times(1)).incrementFailedJobs();
        verify(metricsService, times(1)).recordExecutionTime(anyLong());
        verify(auditLogRepository, times(1)).save(any(AuditLog.class));
    }
}
