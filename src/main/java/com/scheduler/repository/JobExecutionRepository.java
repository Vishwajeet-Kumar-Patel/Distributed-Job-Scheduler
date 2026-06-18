package com.scheduler.repository;

import com.scheduler.model.JobExecution;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface JobExecutionRepository extends JpaRepository<JobExecution, Long> {
    List<JobExecution> findByJobId(Long jobId);
    Page<JobExecution> findByJobId(Long jobId, Pageable pageable);
    List<JobExecution> findByWorkerId(String workerId);
}
