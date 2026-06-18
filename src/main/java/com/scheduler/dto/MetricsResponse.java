package com.scheduler.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class MetricsResponse {
    private long totalJobs;
    private long runningJobs;
    private long failedJobs;
    private double successRate;
    private long highPriorityQueueLength;
    private long mediumPriorityQueueLength;
    private long lowPriorityQueueLength;
    private int activeWorkers;
}
