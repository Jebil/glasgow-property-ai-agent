package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.UserScrapeScheduleEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface UserScrapeScheduleRepository extends JpaRepository<UserScrapeScheduleEntity, String> {

    List<UserScrapeScheduleEntity> findByEnabledTrue();
}
