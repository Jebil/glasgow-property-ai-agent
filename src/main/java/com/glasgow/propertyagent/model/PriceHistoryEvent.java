package com.glasgow.propertyagent.model;

import java.time.Instant;

/**
 * Single chronological asking-price or qualifier event for a property listing (P3-03).
 */
public record PriceHistoryEvent(
    int priceGbp,
    Integer previousPriceGbp,
    int deltaGbp,
    String priceQualifier,
    String eventType,
    Instant recordedAt
) {}
