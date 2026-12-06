package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.ScrapeQueueEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

public interface ScrapeQueueRepository extends JpaRepository<ScrapeQueueEntity, String> {

    List<ScrapeQueueEntity> findByStatusOrderByDiscoveredAtAscListingIdAsc(String status);

    long countByStatus(String status);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'QUEUED', q.startedAt = NULL, q.updatedAt = :now WHERE q.status = 'IN_PROGRESS'")
    int resetStaleInProgressToQueued(@Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'QUEUED', q.startedAt = NULL, q.updatedAt = :now WHERE q.listingId = :listingId AND q.status = 'IN_PROGRESS'")
    int resetSingleInProgressToQueued(@Param("listingId") String listingId, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'IN_PROGRESS', q.attempts = q.attempts + 1, q.startedAt = :now, q.updatedAt = :now, q.lastError = NULL WHERE q.listingId = :listingId")
    int markInProgress(@Param("listingId") String listingId, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'COMPLETED', q.completedAt = :now, q.updatedAt = :now, q.lastError = NULL WHERE q.listingId = :listingId")
    int markCompleted(@Param("listingId") String listingId, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'FAILED', q.updatedAt = :now, q.lastError = :error WHERE q.listingId = :listingId")
    int markFailed(@Param("listingId") String listingId, @Param("error") String error, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE ScrapeQueueEntity q SET q.status = 'QUEUED', q.startedAt = NULL, q.updatedAt = :now, q.lastError = NULL WHERE q.status = 'FAILED'")
    int requeueAllFailed(@Param("now") Instant now);
}
