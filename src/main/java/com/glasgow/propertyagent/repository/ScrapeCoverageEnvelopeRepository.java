package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.ScrapeCoverageEnvelopeEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public interface ScrapeCoverageEnvelopeRepository extends JpaRepository<ScrapeCoverageEnvelopeEntity, Long> {

    List<ScrapeCoverageEnvelopeEntity> findByCoveredAtAfterOrderByCoveredAtDesc(Instant cutoff);
}
