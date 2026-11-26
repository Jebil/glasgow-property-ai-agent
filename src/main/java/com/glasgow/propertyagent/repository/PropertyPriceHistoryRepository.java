package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.PropertyPriceHistoryEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface PropertyPriceHistoryRepository extends JpaRepository<PropertyPriceHistoryEntity, Long> {

    List<PropertyPriceHistoryEntity> findByListingIdOrderByRecordedAtDescIdDesc(String listingId);

    List<PropertyPriceHistoryEntity> findByListingIdInOrderByRecordedAtDescIdDesc(Collection<String> listingIds);
}
