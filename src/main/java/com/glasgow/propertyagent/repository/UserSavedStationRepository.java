package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.UserSavedStationEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserSavedStationRepository extends JpaRepository<UserSavedStationEntity, Long> {

    List<UserSavedStationEntity> findByUserIdOrderByDefaultStationDescSortOrderAscIdAsc(String userId);

    Optional<UserSavedStationEntity> findByIdAndUserId(Long id, String userId);

    long countByUserId(String userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE UserSavedStationEntity s SET s.defaultStation = false, s.updatedAt = :updatedAt WHERE s.userId = :userId AND s.defaultStation = true")
    int clearDefaultForUser(@Param("userId") String userId, @Param("updatedAt") Instant updatedAt);
}
