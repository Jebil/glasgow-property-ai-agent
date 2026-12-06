package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.app.UserProfileService;
import com.glasgow.propertyagent.service.schedule.UserScrapeScheduleService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Exposes the authenticated user's profile, synced preferences, and saved target stations.
 */
@RestController
@RequestMapping("/api/me")
public class UserProfileController {

    private final UserProfileService userProfileService;
    private volatile UserScrapeScheduleService scrapeScheduleService;

    public UserProfileController() {
        this(new UserProfileService(), new UserScrapeScheduleService());
    }

    @Autowired
    public UserProfileController(UserProfileService userProfileService) {
        this(userProfileService, new UserScrapeScheduleService());
    }

    public UserProfileController(
            UserProfileService userProfileService,
            UserScrapeScheduleService scrapeScheduleService) {
        this.userProfileService = userProfileService != null ? userProfileService : new UserProfileService();
        this.scrapeScheduleService = scrapeScheduleService != null ? scrapeScheduleService : new UserScrapeScheduleService();
    }

    @Autowired(required = false)
    public void setScrapeScheduleService(UserScrapeScheduleService scrapeScheduleService) {
        if (scrapeScheduleService != null) {
            this.scrapeScheduleService = scrapeScheduleService;
        }
    }

    @GetMapping
    public CurrentUser getCurrentUser(HttpServletRequest request) {
        return RequestUserContext.fromRequest(request);
    }

    @GetMapping("/preferences")
    public UserProfileService.UserPreferencesDto getPreferences(HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return userProfileService.getPreferences(userId);
    }

    @PutMapping("/preferences")
    public UserProfileService.UserPreferencesDto savePreferences(
            HttpServletRequest request,
            @Valid @RequestBody UserProfileService.UserPreferencesDto preferences) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return userProfileService.savePreferences(userId, preferences);
    }

    @GetMapping("/saved-stations")
    public List<UserProfileService.SavedStationDto> listSavedStations(HttpServletRequest request) {
        String userId = RequestUserContext.fromRequest(request).userId();
        return userProfileService.listSavedStations(userId);
    }

    @PostMapping("/saved-stations")
    public ResponseEntity<?> createSavedStation(
            HttpServletRequest request,
            @Valid @RequestBody UserProfileService.SavedStationRequest stationReq) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            UserProfileService.SavedStationDto created = userProfileService.createSavedStation(userId, stationReq);
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/saved-stations/{id}")
    public ResponseEntity<?> updateSavedStation(
            HttpServletRequest request,
            @PathVariable Long id,
            @Valid @RequestBody UserProfileService.SavedStationRequest stationReq) {
        String userId = RequestUserContext.fromRequest(request).userId();
        try {
            return userProfileService.updateSavedStation(userId, id, stationReq)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/saved-stations/{id}")
    public ResponseEntity<?> deleteSavedStation(
            HttpServletRequest request,
            @PathVariable Long id) {
        String userId = RequestUserContext.fromRequest(request).userId();
        if (!userProfileService.deleteSavedStation(userId, id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("deleted", true, "id", id));
    }

    @GetMapping("/scrape-schedule")
    public UserScrapeScheduleService.UserScrapeScheduleDto getMyScrapeSchedule(HttpServletRequest request) {
        CurrentUser user = RequestUserContext.fromRequest(request);
        return scrapeScheduleService.getSchedule(user);
    }

    @PutMapping("/scrape-schedule")
    public UserScrapeScheduleService.UserScrapeScheduleDto saveMyScrapeSchedule(
            HttpServletRequest request,
            @Valid @RequestBody UserScrapeScheduleService.UserScrapeScheduleRequest scheduleReq) {
        CurrentUser user = RequestUserContext.fromRequest(request);
        return scrapeScheduleService.saveSchedule(user, scheduleReq);
    }
}
