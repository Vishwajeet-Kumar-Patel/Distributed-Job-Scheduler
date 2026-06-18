package com.scheduler.dto;

import com.scheduler.model.JobExecution;
import lombok.Builder;
import lombok.Data;

import java.util.List;

@Data
@Builder
public class JobDetailResponse {
    private JobResponse job;
    private List<JobExecution> executions;
}
