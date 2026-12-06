package com.glasgow.propertyagent.model;

import java.util.List;

/**
 * FEAT-05 & FEAT-06: Persistent buyer shortlist, hide/dismiss, viewing status/notes,
 * inspected Scottish Home Report fields, and private comment count for a property.
 */
public record BuyerWorkflowState(
    boolean shortlisted,
    boolean hidden,
    String viewingStatus, // NONE, BOOKED, VISITED, OFFER_PLACED
    String viewingNotes,
    Integer homeReportValuationGbp,
    Double floorAreaSqm,
    String councilTaxBand,
    String hrEnergyBand,
    Integer hrCategory1Count,
    Integer hrCategory2Count,
    Integer hrCategory3Count,
    List<String> hrRepairWarnings,
    String hrSummary,
    int commentsCount
) {
    /**
     * Backward-compatible 13-arg constructor defaulting commentsCount to 0.
     */
    public BuyerWorkflowState(
        boolean shortlisted,
        boolean hidden,
        String viewingStatus,
        String viewingNotes,
        Integer homeReportValuationGbp,
        Double floorAreaSqm,
        String councilTaxBand,
        String hrEnergyBand,
        Integer hrCategory1Count,
        Integer hrCategory2Count,
        Integer hrCategory3Count,
        List<String> hrRepairWarnings,
        String hrSummary
    ) {
        this(
            shortlisted, hidden, viewingStatus, viewingNotes,
            homeReportValuationGbp, floorAreaSqm, councilTaxBand, hrEnergyBand,
            hrCategory1Count, hrCategory2Count, hrCategory3Count, hrRepairWarnings, hrSummary,
            0
        );
    }

    public BuyerWorkflowState withCommentsCount(int count) {
        return new BuyerWorkflowState(
            shortlisted, hidden, viewingStatus, viewingNotes,
            homeReportValuationGbp, floorAreaSqm, councilTaxBand, hrEnergyBand,
            hrCategory1Count, hrCategory2Count, hrCategory3Count, hrRepairWarnings, hrSummary,
            Math.max(0, count)
        );
    }

    public static BuyerWorkflowState empty() {
        return new BuyerWorkflowState(
            false, false, "NONE", "",
            null, null, null, null,
            null, null, null, List.of(), null,
            0
        );
    }
}
