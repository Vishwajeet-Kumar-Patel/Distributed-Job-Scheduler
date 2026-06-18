package com.scheduler.repository;

import com.scheduler.model.Job;
import com.scheduler.model.JobStatus;
import com.scheduler.model.User;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface JobRepository extends JpaRepository<Job, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")})
    @Query("SELECT j FROM Job j WHERE j.status = :status AND j.scheduledAt <= :now")
    List<Job> findDueJobs(@Param("status") JobStatus status, @Param("now") LocalDateTime now, Pageable pageable);

    List<Job> findByUser(User user);

    Page<Job> findByUser(User user, Pageable pageable);

    @Query("SELECT j.status, COUNT(j) FROM Job j GROUP BY j.status")
    List<Object[]> countJobsByStatus();

    List<Job> findByStatus(JobStatus status);

    @Query("SELECT j FROM Job j WHERE j.status = 'FAILED' OR j.status = 'FAILED_PERMANENTLY'")
    List<Job> findFailedJobs();
}
