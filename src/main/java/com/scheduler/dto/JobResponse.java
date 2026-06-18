package com.scheduler.dto;

import com.scheduler.model.JobPriority;
import com.scheduler.model.JobStatus;
import com.scheduler.model.JobType;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class JobResponse {
    private Long id;
    private String name;
    private JobType type;
    private JobStatus status;
    private JobPriority priority;
    private int retryCount;
    private int maxRetries;
    private int timeout;
    private String cronExpression;
    private LocalDateTime scheduledAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String ownerUsername;
}
