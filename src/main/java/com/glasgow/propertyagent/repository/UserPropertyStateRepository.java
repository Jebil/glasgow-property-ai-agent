package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.UserPropertyStateEntity;
import com.glasgow.propertyagent.entity.UserPropertyStateId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserPropertyStateRepository extends JpaRepository<UserPropertyStateEntity, UserPropertyStateId> {

    interface WorkflowSummaryProjection {
        long getShortlistedCount();
        long getHiddenCount();
        long getHomeReportCount();
    }

    List<UserPropertyStateEntity> findAllByUserIdAndListingIdIn(String userId, Collection<String> listingIds);

    Optional<UserPropertyStateEntity> findByUserIdAndListingId(String userId, String listingId);

    @Query("""
        SELECT COALESCE(SUM(CASE WHEN u.shortlisted = true AND u.hidden = false THEN 1 ELSE 0 END), 0) AS shortlistedCount,
               COALESCE(SUM(CASE WHEN u.hidden = true THEN 1 ELSE 0 END), 0) AS hiddenCount,
               COALESCE(SUM(CASE WHEN u.homeReportValuationGbp IS NOT NULL THEN 1 ELSE 0 END), 0) AS homeReportCount
        FROM UserPropertyStateEntity u
        WHERE u.userId = :userId
        """)
    WorkflowSummaryProjection fetchWorkflowSummaryCounts(@Param("userId") String userId);

    /**
     * Atomic ON CONFLICT upsert scoped to (user_id, listing_id) preventing duplicate-key races across concurrent updates.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(nativeQuery = true, value = """
        INSERT INTO user_property_state (
            user_id, listing_id, shortlisted, hidden, viewing_status, viewing_notes,
            home_report_valuation_gbp, floor_area_sqm, council_tax_band, updated_at
        )
        VALUES (
            :userId,
            :listingId,
            COALESCE(:shortlisted, false),
            COALESCE(:hidden, false),
            COALESCE(:viewingStatus, 'NONE'),
            :viewingNotes,
            :hrVal,
            :floorSqm,
            :councilTaxBand,
            :updatedAt
        )
        ON CONFLICT (user_id, listing_id) DO UPDATE SET
            shortlisted = CASE
                WHEN :shortlisted IS NOT NULL THEN :shortlisted
                WHEN :hidden = true THEN false
                ELSE user_property_state.shortlisted
            END,
            hidden = CASE
                WHEN :hidden IS NOT NULL THEN :hidden
                WHEN :shortlisted = true THEN false
                ELSE user_property_state.hidden
            END,
            viewing_status = COALESCE(:viewingStatus, user_property_state.viewing_status),
            viewing_notes = CASE WHEN :notesSet = true THEN :viewingNotes ELSE user_property_state.viewing_notes END,
            home_report_valuation_gbp = CASE WHEN :hrValSet = true THEN :hrVal ELSE user_property_state.home_report_valuation_gbp END,
            floor_area_sqm = CASE WHEN :floorSqmSet = true THEN :floorSqm ELSE user_property_state.floor_area_sqm END,
            council_tax_band = CASE WHEN :taxBandSet = true THEN :councilTaxBand ELSE user_property_state.council_tax_band END,
            updated_at = :updatedAt
        """)
    int upsertWorkflowStateAtomic(
        @Param("userId") String userId,
        @Param("listingId") String listingId,
        @Param("shortlisted") Boolean shortlisted,
        @Param("hidden") Boolean hidden,
        @Param("viewingStatus") String viewingStatus,
        @Param("notesSet") boolean notesSet,
        @Param("viewingNotes") String viewingNotes,
        @Param("hrValSet") boolean hrValSet,
        @Param("hrVal") Integer hrVal,
        @Param("floorSqmSet") boolean floorSqmSet,
        @Param("floorSqm") Double floorSqm,
        @Param("taxBandSet") boolean taxBandSet,
        @Param("councilTaxBand") String councilTaxBand,
        @Param("updatedAt") Instant updatedAt
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(nativeQuery = true, value = """
        INSERT INTO user_property_state (
            user_id, listing_id, shortlisted, hidden, viewing_status,
            home_report_valuation_gbp, floor_area_sqm, council_tax_band,
            hr_energy_band, hr_category1_count, hr_category2_count, hr_category3_count,
            hr_repair_warnings_json, hr_summary, updated_at
        )
        VALUES (
            :userId, :listingId, false, false, 'NONE',
            :hrVal, :floorSqm, :councilTaxBand,
            :hrEnergyBand, :cat1, :cat2, :cat3,
            :warningsJson, :hrSummary, :updatedAt
        )
        ON CONFLICT (user_id, listing_id) DO UPDATE SET
            home_report_valuation_gbp = COALESCE(:hrVal, user_property_state.home_report_valuation_gbp),
            floor_area_sqm = COALESCE(:floorSqm, user_property_state.floor_area_sqm),
            council_tax_band = COALESCE(:councilTaxBand, user_property_state.council_tax_band),
            hr_energy_band = COALESCE(:hrEnergyBand, user_property_state.hr_energy_band),
            hr_category1_count = :cat1,
            hr_category2_count = :cat2,
            hr_category3_count = :cat3,
            hr_repair_warnings_json = :warningsJson,
            hr_summary = :hrSummary,
            updated_at = :updatedAt
        """)
    int upsertHomeReportAnalysisAtomic(
        @Param("userId") String userId,
        @Param("listingId") String listingId,
        @Param("hrVal") Integer hrVal,
        @Param("floorSqm") Double floorSqm,
        @Param("councilTaxBand") String councilTaxBand,
        @Param("hrEnergyBand") String hrEnergyBand,
        @Param("cat1") int cat1,
        @Param("cat2") int cat2,
        @Param("cat3") int cat3,
        @Param("warningsJson") String warningsJson,
        @Param("hrSummary") String hrSummary,
        @Param("updatedAt") Instant updatedAt
    );

    @Query("SELECT u.listingId FROM UserPropertyStateEntity u WHERE u.userId = :userId AND u.shortlisted = true AND u.hidden = false")
    List<String> findShortlistedListingIds(@Param("userId") String userId);

    @Query("SELECT u.listingId FROM UserPropertyStateEntity u WHERE u.userId = :userId AND u.hidden = true")
    List<String> findHiddenListingIds(@Param("userId") String userId);

    long countByShortlistedTrueAndHiddenFalse();

    long countByHiddenTrue();

    long countByHomeReportValuationGbpIsNotNull();
}
