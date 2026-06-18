package com.scheduler.dto;

import com.scheduler.model.WorkerStatus;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class WorkerNodeResponse {
    private String id;
    private WorkerStatus status;
    private LocalDateTime lastHeartbeat;
    private LocalDateTime createdAt;
}
