package com.glasgow.propertyagent.entity;

import com.glasgow.propertyagent.security.CurrentUser;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Getter
@Setter
@IdClass(UserPropertyStateId.class)
@Table(name = "user_property_state")
public class UserPropertyStateEntity {

    @Id
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId = CurrentUser.LOCAL_ADMIN_ID;

    @Id
    @Column(name = "listing_id", nullable = false)
    private String listingId;

    @Column(nullable = false)
    private boolean shortlisted = false;

    @Column(nullable = false)
    private boolean hidden = false;

    @Column(name = "viewing_status", nullable = false, length = 32)
    private String viewingStatus = "NONE";

    @Column(name = "viewing_notes", columnDefinition = "TEXT")
    private String viewingNotes;

    @Column(name = "home_report_valuation_gbp")
    private Integer homeReportValuationGbp;

    @Column(name = "floor_area_sqm")
    private Double floorAreaSqm;

    @Column(name = "council_tax_band", length = 8)
    private String councilTaxBand;

    @Column(name = "hr_energy_band", length = 8)
    private String hrEnergyBand;

    @Column(name = "hr_category1_count")
    private Integer hrCategory1Count;

    @Column(name = "hr_category2_count")
    private Integer hrCategory2Count;

    @Column(name = "hr_category3_count")
    private Integer hrCategory3Count;

    @Column(name = "hr_repair_warnings_json", columnDefinition = "TEXT")
    private String hrRepairWarningsJson;

    @Column(name = "hr_summary", columnDefinition = "TEXT")
    private String hrSummary;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public void setUserId(String userId) {
        this.userId = (userId == null || userId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : userId;
    }
}
