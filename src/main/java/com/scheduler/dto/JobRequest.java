package com.scheduler.dto;

import com.scheduler.model.JobPriority;
import com.scheduler.model.JobType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class JobRequest {

    @NotBlank
    private String name;

    @NotNull
    private JobType type;

    private LocalDateTime scheduleTime; // For ONETIME jobs

    private String cronExpression; // For RECURRING jobs

    @NotNull
    private JobPriority priority;

    private Integer retryCount; // Map to maxRetries in Job entity

    private Integer timeout; // in seconds
}
