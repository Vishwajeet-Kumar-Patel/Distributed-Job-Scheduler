package com.scheduler.repository;

import com.scheduler.model.AuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {
    List<AuditLog> findByJobId(Long jobId);
    Page<AuditLog> findByJobId(Long jobId, Pageable pageable);
}
