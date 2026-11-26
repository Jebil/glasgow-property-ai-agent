package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.UserPropertyStateEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface UserPropertyStateRepository extends JpaRepository<UserPropertyStateEntity, String> {

    interface WorkflowSummaryProjection {
        long getShortlistedCount();
        long getHiddenCount();
        long getHomeReportCount();
    }

    List<UserPropertyStateEntity> findAllByListingIdIn(Collection<String> listingIds);

    @Query("""
        SELECT COALESCE(SUM(CASE WHEN u.shortlisted = true AND u.hidden = false THEN 1 ELSE 0 END), 0) AS shortlistedCount,
               COALESCE(SUM(CASE WHEN u.hidden = true THEN 1 ELSE 0 END), 0) AS hiddenCount,
               COALESCE(SUM(CASE WHEN u.homeReportValuationGbp IS NOT NULL THEN 1 ELSE 0 END), 0) AS homeReportCount
        FROM UserPropertyStateEntity u
        """)
    WorkflowSummaryProjection fetchWorkflowSummaryCounts();

    /**
     * Atomic ON CONFLICT upsert preventing duplicate-key races when two workflow updates arrive concurrently (B4-11).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(nativeQuery = true, value = """
        INSERT INTO user_property_state (
            listing_id, shortlisted, hidden, viewing_status, viewing_notes,
            home_report_valuation_gbp, floor_area_sqm, council_tax_band, updated_at
        )
        VALUES (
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
        ON CONFLICT (listing_id) DO UPDATE SET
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

    long countByShortlistedTrueAndHiddenFalse();

    long countByHiddenTrue();

    long countByHomeReportValuationGbpIsNotNull();
}
