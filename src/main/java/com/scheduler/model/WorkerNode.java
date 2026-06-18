package com.scheduler.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "worker_nodes")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkerNode {

    @Id
    @Column(length = 255)
    private String id; // Hostname or unique UUID

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 50)
    private WorkerStatus status;

    @Column(name = "last_heartbeat", nullable = false)
    private LocalDateTime lastHeartbeat;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.lastHeartbeat = LocalDateTime.now();
    }
}
