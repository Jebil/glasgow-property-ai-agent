package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * Dedicated REST controller for strictly private per-user Buyer Workflow state
 * (shortlist, hidden/dismissed, viewing status & notes, timestamped comments)
 * and Scottish Home Report PDF / Single Survey text analysis (FEAT-05, FEAT-06).
 */
@RestController
@RequestMapping("/api/properties")
public class BuyerWorkflowController {

    private static final Logger log = LoggerFactory.getLogger(BuyerWorkflowController.class);

    private final BuyerWorkflowService buyerWorkflowService;
    private final HomeReportAnalyzerService homeReportAnalyzerService;
    private final IndexedPropertyRepository repository;

    @Autowired
    public BuyerWorkflowController(
            BuyerWorkflowService buyerWorkflowService,
            HomeReportAnalyzerService homeReportAnalyzerService,
            IndexedPropertyRepository repository) {
        this.buyerWorkflowService = buyerWorkflowService;
        this.homeReportAnalyzerService = homeReportAnalyzerService;
        this.repository = repository;
    }

    /**
     * FEAT-05: Per-user summary counts of shortlisted, hidden/dismissed, and Home-Report-inspected properties.
     */
    @GetMapping("/workflow-summary")
    public BuyerWorkflowService.WorkflowSummary getWorkflowSummary(HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return buyerWorkflowService.getSummary(userId);
    }

    /**
     * FEAT-05: Update shortlist star, hide/dismiss toggle, viewing status, personal notes, or manual HR override.
     */
    @PutMapping("/{listingId}/workflow")
    public BuyerWorkflowState updatePropertyWorkflow(
            @PathVariable String listingId,
            @Valid @RequestBody BuyerWorkflowService.WorkflowUpdateRequest req,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return buyerWorkflowService.updateWorkflow(userId, listingId, req);
    }

    /**
     * Milestone 2: List current user's private timestamped comments on a property.
     */
    @GetMapping("/{listingId}/comments")
    public List<BuyerWorkflowService.PropertyComment> listComments(
            @PathVariable String listingId,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return buyerWorkflowService.listComments(userId, listingId);
    }

    /**
     * Milestone 2: Add a new private timestamped comment on a property.
     */
    @PostMapping("/{listingId}/comments")
    public ResponseEntity<?> addComment(
            @PathVariable String listingId,
            @Valid @RequestBody BuyerWorkflowService.CommentBodyRequest req,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            BuyerWorkflowService.PropertyComment created = buyerWorkflowService.addComment(userId, listingId, req.body());
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IllegalArgumentException badReq) {
            return ResponseEntity.badRequest().body(Map.of("error", badReq.getMessage()));
        }
    }

    /**
     * Milestone 2: Update one of the current user's own private comments.
     */
    @PutMapping("/{listingId}/comments/{commentId}")
    public ResponseEntity<?> updateComment(
            @PathVariable String listingId,
            @PathVariable Long commentId,
            @Valid @RequestBody BuyerWorkflowService.CommentBodyRequest req,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            return buyerWorkflowService.updateComment(userId, listingId, commentId, req.body())
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException badReq) {
            return ResponseEntity.badRequest().body(Map.of("error", badReq.getMessage()));
        }
    }

    /**
     * Milestone 2: Delete one of the current user's own private comments.
     */
    @DeleteMapping("/{listingId}/comments/{commentId}")
    public ResponseEntity<?> deleteComment(
            @PathVariable String listingId,
            @PathVariable Long commentId,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        if (!buyerWorkflowService.deleteComment(userId, listingId, commentId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("deleted", true, "id", commentId));
    }

    private static final int MAX_HOME_REPORT_TEXT_CHARS = 500_000;

    public record HomeReportTextRequest(String rawText) {}

    /**
     * FEAT-06: Upload a Scottish Home Report PDF (or text file) strictly private to the signed-in user.
     */
    @PostMapping(value = "/{listingId}/home-report", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadHomeReportPdf(
            @PathVariable String listingId,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            if (file == null || file.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "Please select a Home Report PDF or text file."));
            }
            Integer askingHint = repository != null
                ? repository.findPriceGbpByListingId(listingId).orElse(null)
                : null;
            HomeReportAnalyzerService.HomeReportAnalysis analysis =
                homeReportAnalyzerService.analyzePdfBytes(file.getBytes(), askingHint);
            BuyerWorkflowState updatedWorkflow = buyerWorkflowService.saveHomeReportAnalysis(userId, listingId, analysis);
            return ResponseEntity.ok(Map.of(
                "listingId", listingId,
                "analysis", analysis,
                "workflow", updatedWorkflow,
                "summaryCounts", buyerWorkflowService.getSummary(userId)
            ));
        } catch (IllegalArgumentException badReq) {
            return ResponseEntity.badRequest().body(Map.of("error", badReq.getMessage()));
        } catch (Exception e) {
            log.warn("Home Report upload parse error for {}: {}", listingId, e.getMessage());
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(Map.of("error", "Could not parse the uploaded Home Report file. Check that it is a valid, unencrypted PDF or text report."));
        }
    }

    /**
     * FEAT-06: Paste Single Survey / Home Report text directly (persisted privately per user).
     */
    @PostMapping(value = "/{listingId}/home-report-text", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> analyzeHomeReportText(
            @PathVariable String listingId,
            @RequestBody HomeReportTextRequest req,
            HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            if (req == null || req.rawText() == null || req.rawText().isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("error", "Paste Single Survey / Home Report text to analyze."));
            }
            if (req.rawText().length() > MAX_HOME_REPORT_TEXT_CHARS) {
                return ResponseEntity.badRequest().body(Map.of("error", "Home Report text exceeds the 500,000 character limit."));
            }
            Integer askingHint = repository != null
                ? repository.findPriceGbpByListingId(listingId).orElse(null)
                : null;
            HomeReportAnalyzerService.HomeReportAnalysis analysis =
                homeReportAnalyzerService.analyzeHomeReportText(req.rawText(), askingHint);
            BuyerWorkflowState updatedWorkflow = buyerWorkflowService.saveHomeReportAnalysis(userId, listingId, analysis);
            return ResponseEntity.ok(Map.of(
                "listingId", listingId,
                "analysis", analysis,
                "workflow", updatedWorkflow,
                "summaryCounts", buyerWorkflowService.getSummary(userId)
            ));
        } catch (IllegalArgumentException badReq) {
            return ResponseEntity.badRequest().body(Map.of("error", badReq.getMessage()));
        } catch (Exception e) {
            log.warn("Home Report text analysis error for {}: {}", listingId, e.getMessage());
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(Map.of("error", "Failed to analyze the submitted Home Report text."));
        }
    }
}
