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
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class JobPollingSchedulerTest {

    @Mock
    private JobRepository jobRepository;

    @Mock
    private JobExecutionRepository jobExecutionRepository;

    @Mock
    private AuditLogRepository auditLogRepository;

    @Mock
    private RedisQueueService redisQueueService;

    @InjectMocks
    private JobPollingScheduler jobPollingScheduler;

    @BeforeEach
    public void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    public void testPollOneTimeJob() {
        // Arrange
        Job job = Job.builder()
                .id(1L)
                .name("Test One-Time Job")
                .type(JobType.ONETIME)
                .status(JobStatus.PENDING)
                .priority(JobPriority.HIGH)
                .retryCount(0)
                .maxRetries(3)
                .timeout(60)
                .scheduledAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5))
                .build();

        when(jobRepository.findDueJobs(eq(JobStatus.PENDING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>(Collections.singletonList(job)));
        when(jobRepository.findDueJobs(eq(JobStatus.RETRYING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>());
        
        JobExecution savedExecution = JobExecution.builder()
                .id(100L)
                .jobId(1L)
                .status(ExecutionStatus.QUEUED)
                .attemptNumber(1)
                .build();
        when(jobExecutionRepository.save(any(JobExecution.class))).thenReturn(savedExecution);

        // Act
        jobPollingScheduler.processDueBatch();

        // Assert
        assertEquals(JobStatus.QUEUED, job.getStatus());
        verify(jobRepository, times(1)).save(job);
        
        ArgumentCaptor<JobExecution> execCaptor = ArgumentCaptor.forClass(JobExecution.class);
        verify(jobExecutionRepository, times(1)).save(execCaptor.capture());
        JobExecution execution = execCaptor.getValue();
        assertEquals(1, execution.getAttemptNumber());
        assertEquals(ExecutionStatus.QUEUED, execution.getStatus());

        verify(redisQueueService, times(1)).pushJob(eq(1L), any(), eq(JobPriority.HIGH));
        verify(auditLogRepository, times(1)).save(any(AuditLog.class));
    }

    @Test
    public void testPollRecurringJob() {
        // Arrange
        Job job = Job.builder()
                .id(2L)
                .name("Test Recurring Job")
                .type(JobType.RECURRING)
                .status(JobStatus.PENDING)
                .priority(JobPriority.MEDIUM)
                .cronExpression("0 0 12 * * ?") // every day at 12 PM
                .scheduledAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5))
                .build();

        when(jobRepository.findDueJobs(eq(JobStatus.PENDING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>(Collections.singletonList(job)));
        when(jobRepository.findDueJobs(eq(JobStatus.RETRYING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>());
        
        JobExecution savedExecution = JobExecution.builder()
                .id(200L)
                .jobId(2L)
                .status(ExecutionStatus.QUEUED)
                .attemptNumber(1)
                .build();
        when(jobExecutionRepository.save(any(JobExecution.class))).thenReturn(savedExecution);

        // Act
        jobPollingScheduler.processDueBatch();

        // Assert
        assertEquals(JobStatus.PENDING, job.getStatus());
        assertNotNull(job.getScheduledAt());
        assertTrue(job.getScheduledAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))); // Must schedule in future
        
        verify(jobRepository, times(1)).save(job);
        verify(redisQueueService, times(1)).pushJob(eq(2L), any(), eq(JobPriority.MEDIUM));
    }

    @Test
    public void testPollerUsesUtcForDueJobComparison() {
        when(jobRepository.findDueJobs(eq(JobStatus.PENDING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>());
        when(jobRepository.findDueJobs(eq(JobStatus.RETRYING), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(new ArrayList<>());

        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);
        jobPollingScheduler.processDueBatch();
        LocalDateTime after = LocalDateTime.now(ZoneOffset.UTC);

        ArgumentCaptor<LocalDateTime> nowCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(jobRepository, times(2)).findDueJobs(any(JobStatus.class), nowCaptor.capture(), any(Pageable.class));
        for (LocalDateTime comparisonTime : nowCaptor.getAllValues()) {
            assertFalse(comparisonTime.isBefore(before));
            assertFalse(comparisonTime.isAfter(after));
        }
    }
}
