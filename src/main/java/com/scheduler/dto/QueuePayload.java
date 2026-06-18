package com.scheduler.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QueuePayload {
    private Long jobId;
    private Long executionId;
    private String queueName; // Track which queue it came from
}
