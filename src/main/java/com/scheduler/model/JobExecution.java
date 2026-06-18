package com.scheduler.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "job_executions", indexes = {
    @Index(name = "idx_job_executions_job", columnList = "job_id"),
    @Index(name = "idx_job_executions_status_scheduled", columnList = "status, scheduled_at")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class JobExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 50)
    private ExecutionStatus status;

    @Column(name = "worker_id", nullable = false, length = 255)
    private String workerId;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Column(name = "scheduled_at", nullable = false)
    private LocalDateTime scheduledAt;
}
