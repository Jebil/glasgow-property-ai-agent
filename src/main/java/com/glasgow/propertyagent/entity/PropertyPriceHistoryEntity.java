package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@Setter
@Table(name = "property_price_history")
public class PropertyPriceHistoryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "listing_id", nullable = false, length = 255)
    private String listingId;

    @Column(name = "price_gbp", nullable = false)
    private int priceGbp;

    @Column(name = "previous_price_gbp")
    private Integer previousPriceGbp;

    @Column(name = "price_qualifier", length = 64)
    private String priceQualifier;

    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;
}
