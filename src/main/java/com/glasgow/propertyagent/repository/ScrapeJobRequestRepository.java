package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.ScrapeJobRequestEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ScrapeJobRequestRepository extends JpaRepository<ScrapeJobRequestEntity, Long> {

    List<ScrapeJobRequestEntity> findByStatusInOrderByCreatedAtAscJobIdAsc(Collection<String> statuses);

    List<ScrapeJobRequestEntity> findTop10ByStatusInOrderByFinishedAtDescJobIdDesc(Collection<String> statuses);

    Optional<ScrapeJobRequestEntity> findFirstByRequestedByUserIdAndStatusInOrderByCreatedAtAscJobIdAsc(
        String userId,
        Collection<String> statuses
    );

    boolean existsByRequestedByUserIdAndStatusInAndBypassUserLimitFalse(
        String userId,
        Collection<String> statuses
    );

    Optional<ScrapeJobRequestEntity> findFirstByStatusOrderByCreatedAtAscJobIdAsc(String status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE ScrapeJobRequestEntity j SET j.status = 'QUEUED', j.startedAt = null WHERE j.status = 'RUNNING'")
    int recoverStaleRunningJobs();
}
