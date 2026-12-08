package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.app.NetworkRailFeedSyncService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    public record RailFeedSyncRequest(
        String username,
        String password,
        String feedType,
        Boolean refreshPropertyCommutes
    ) {}

    public record RecompileRailFeedRequest(
        Boolean refreshPropertyCommutes
    ) {}

    private final NetworkRailFeedSyncService railFeedSyncService;

    public AdminController(NetworkRailFeedSyncService railFeedSyncService) {
        this.railFeedSyncService = railFeedSyncService;
    }

    @GetMapping("/rail-schedule/status")
    public NetworkRailFeedSyncService.RailSyncStatus getRailScheduleStatus(HttpServletRequest httpRequest) {
        RequestUserContext.requireAdmin(httpRequest);
        return railFeedSyncService.getStatus();
    }

    @PostMapping("/rail-schedule/sync")
    public ResponseEntity<?> downloadAndSyncRailSchedule(
            @RequestBody RailFeedSyncRequest request,
            HttpServletRequest httpRequest) {
        RequestUserContext.requireAdmin(httpRequest);
        if (request == null || request.username() == null || request.username().isBlank()
                || request.password() == null || request.password().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                "message", "Network Rail username/email and password are required."
            ));
        }
        boolean refreshDb = request.refreshPropertyCommutes() == null || request.refreshPropertyCommutes();
        try {
            Optional<NetworkRailFeedSyncService.RailSyncStatus> started = railFeedSyncService.startDownloadAndProcess(
                request.username(),
                request.password(),
                request.feedType(),
                refreshDb
            );
            if (started.isEmpty()) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "message", "A Network Rail feed sync or compile is already running.",
                    "status", railFeedSyncService.getStatus()
                ));
            }
            return ResponseEntity.accepted().body(started.get());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/rail-schedule/recompile")
    public ResponseEntity<?> recompileLocalRailSchedule(
            @RequestBody(required = false) RecompileRailFeedRequest request,
            HttpServletRequest httpRequest) {
        RequestUserContext.requireAdmin(httpRequest);
        boolean refreshDb = request == null || request.refreshPropertyCommutes() == null || request.refreshPropertyCommutes();
        try {
            Optional<NetworkRailFeedSyncService.RailSyncStatus> started =
                railFeedSyncService.startRecompileLocalFeed(refreshDb);
            if (started.isEmpty()) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "message", "A Network Rail feed sync or compile is already running.",
                    "status", railFeedSyncService.getStatus()
                ));
            }
            return ResponseEntity.accepted().body(started.get());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/rail-schedule/recalculate-db")
    public ResponseEntity<?> recalculateStoredPropertyCommutes(HttpServletRequest httpRequest) {
        RequestUserContext.requireAdmin(httpRequest);
        int updated = railFeedSyncService.recalculateStoredPropertyCommutes();
        return ResponseEntity.ok(Map.of(
            "updatedCount", updated,
            "message", "Recalculated ScotRail commute times across stored properties (" + updated + " updated)."
        ));
    }
}
