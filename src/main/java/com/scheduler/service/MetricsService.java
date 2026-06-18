package com.scheduler.service;

import com.scheduler.model.JobPriority;
import com.scheduler.model.WorkerStatus;
import com.scheduler.repository.JobRepository;
import com.scheduler.repository.WorkerNodeRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class MetricsService {

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private RedisQueueService redisQueueService;

    @Autowired
    private WorkerNodeRepository workerNodeRepository;

    @Autowired
    private JobRepository jobRepository;

    private Counter totalJobsCounter;
    private Counter successJobsCounter;
    private Counter failedJobsCounter;
    private Timer executionTimer;

    @PostConstruct
    public void init() {
        totalJobsCounter = Counter.builder("jobs.total")
                .description("Total number of jobs created")
                .register(meterRegistry);

        successJobsCounter = Counter.builder("jobs.success")
                .description("Total number of successful job executions")
                .register(meterRegistry);

        failedJobsCounter = Counter.builder("jobs.failed")
                .description("Total number of failed job executions")
                .register(meterRegistry);

        executionTimer = Timer.builder("jobs.execution.time")
                .description("Execution time of jobs")
                .register(meterRegistry);

        // Register dynamic gauges
        Gauge.builder("queue.length.high", () -> redisQueueService.getQueueLength(JobPriority.HIGH))
                .description("Queue length of high priority jobs")
                .register(meterRegistry);

        Gauge.builder("queue.length.medium", () -> redisQueueService.getQueueLength(JobPriority.MEDIUM))
                .description("Queue length of medium priority jobs")
                .register(meterRegistry);

        Gauge.builder("queue.length.low", () -> redisQueueService.getQueueLength(JobPriority.LOW))
                .description("Queue length of low priority jobs")
                .register(meterRegistry);

        Gauge.builder("workers.active", () -> workerNodeRepository.findByStatus(WorkerStatus.ACTIVE).size())
                .description("Number of active worker nodes")
                .register(meterRegistry);
        
        Gauge.builder("jobs.running", () -> jobRepository.findByStatus(com.scheduler.model.JobStatus.RUNNING).size())
                .description("Number of currently running jobs")
                .register(meterRegistry);
    }

    public void incrementTotalJobs() {
        totalJobsCounter.increment();
    }

    public void incrementSuccessJobs() {
        successJobsCounter.increment();
    }

    public void incrementFailedJobs() {
        failedJobsCounter.increment();
    }

    public void recordExecutionTime(long durationMs) {
        executionTimer.record(durationMs, TimeUnit.MILLISECONDS);
    }
}
