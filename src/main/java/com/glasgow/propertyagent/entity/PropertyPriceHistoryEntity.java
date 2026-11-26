package com.glasgow.propertyagent.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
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

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getListingId() { return listingId; }
    public void setListingId(String listingId) { this.listingId = listingId; }

    public int getPriceGbp() { return priceGbp; }
    public void setPriceGbp(int priceGbp) { this.priceGbp = priceGbp; }

    public Integer getPreviousPriceGbp() { return previousPriceGbp; }
    public void setPreviousPriceGbp(Integer previousPriceGbp) { this.previousPriceGbp = previousPriceGbp; }

    public String getPriceQualifier() { return priceQualifier; }
    public void setPriceQualifier(String priceQualifier) { this.priceQualifier = priceQualifier; }

    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }

    public Instant getRecordedAt() { return recordedAt; }
    public void setRecordedAt(Instant recordedAt) { this.recordedAt = recordedAt; }
}
