package com.glasgow.propertyagent.service.schedule;

import com.glasgow.propertyagent.entity.UserScrapeScheduleEntity;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobCoordinator;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Scheduled service to fetch new property listings across portals (Rightmove & OnTheMarket) daily.
 * Runs in Europe/London timezone with bound YAML properties, completion outcome tracking,
 * and bounded deferred retry if a manual scrape is currently holding the lock (B4-01).
 */
@Service
public class PropertyDailyFetchScheduler {

    private static final Logger log = LoggerFactory.getLogger(PropertyDailyFetchScheduler.class);
    private static final int MAX_DEFERRED_RETRIES = 2;

    private final RightmoveScraperService scraperService;
    private final DailyFetchScheduleProperties properties;
    private final Object outcomeLock = new Object();
    private final AtomicBoolean awaitingJobOutcome = new AtomicBoolean(false);
    private final AtomicInteger deferredRetryCount = new AtomicInteger(0);
    private final AtomicReference<ScheduledFuture<?>> pendingRetryFuture = new AtomicReference<>();
    private final AtomicReference<String> expectedJobStartedAt = new AtomicReference<>();
    private final Runnable unsubscribeStatusListener;
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "daily-fetch-retry");
        t.setDaemon(true);
        return t;
    });

    private volatile long retryDelayMs = TimeUnit.MINUTES.toMillis(15);
    private volatile String activeTriggerSource = "SCHEDULED";
    private volatile Instant lastRunTime = null;
    private volatile String lastStatus = "Never executed";
    private volatile DailyScheduleConsolidator dailyScheduleConsolidator;
    private volatile UserScrapeScheduleService userScrapeScheduleService;
    private volatile ScrapeJobCoordinator scrapeJobCoordinator;
    private volatile StationCommuteService stationCommuteService;

    @Autowired(required = false)
    public void setDailyScheduleConsolidator(DailyScheduleConsolidator dailyScheduleConsolidator) {
        this.dailyScheduleConsolidator = dailyScheduleConsolidator;
    }

    @Autowired(required = false)
    public void setUserScrapeScheduleService(UserScrapeScheduleService userScrapeScheduleService) {
        this.userScrapeScheduleService = userScrapeScheduleService;
    }

    @Autowired(required = false)
    public void setScrapeJobCoordinator(ScrapeJobCoordinator scrapeJobCoordinator) {
        this.scrapeJobCoordinator = scrapeJobCoordinator;
    }

    @Autowired(required = false)
    public void setStationCommuteService(StationCommuteService stationCommuteService) {
        this.stationCommuteService = stationCommuteService;
    }

    public PropertyDailyFetchScheduler(RightmoveScraperService scraperService) {
        this(scraperService, new DailyFetchScheduleProperties());
    }

    @Autowired
    public PropertyDailyFetchScheduler(
            RightmoveScraperService scraperService,
            DailyFetchScheduleProperties properties) {
        this.scraperService = scraperService;
        this.properties = properties != null ? properties : new DailyFetchScheduleProperties();
        if (this.scraperService != null) {
            this.unsubscribeStatusListener = this.scraperService.subscribeStatusUpdates(this::onScrapeStatusUpdate);
        } else {
            this.unsubscribeStatusListener = () -> {};
        }
    }

    @PreDestroy
    public void shutdown() {
        try {
            unsubscribeStatusListener.run();
        } catch (Exception e) {
            log.debug("Failed unsubscribing scheduler status listener: {}", e.getMessage());
        }
        ScheduledFuture<?> pending = pendingRetryFuture.getAndSet(null);
        if (pending != null) {
            pending.cancel(false);
        }
        retryExecutor.shutdownNow();
    }

    /**
     * Scheduled daily job to fetch newly listed properties across portals (Rightmove & OnTheMarket).
     * Runs daily at the configured cron schedule in Europe/London timezone (default 4:00 AM UK time).
     */
    @Scheduled(cron = "${property-agent.schedule.cron:0 0 4 * * *}", zone = "Europe/London")
    public void runDailyPropertyFetch() {
        if (!properties.isEnabled()) {
            log.info("Daily property fetch scheduler is disabled (property-agent.schedule.enabled=false). Skipping.");
            return;
        }
        executeFetch("SCHEDULED");
    }

    /**
     * Allows manual or programmatic triggering of the daily fetch job.
     */
    public RightmoveScraperService.ScrapeJobStatus triggerManualFetch() {
        log.info("Manual trigger requested for daily property fetch job.");
        return executeFetch("MANUAL_TRIGGER");
    }

    private RightmoveScraperService.ScrapeJobStatus executeFetch(String triggerSource) {
        ScheduledFuture<?> staleRetry = pendingRetryFuture.getAndSet(null);
        if (staleRetry != null) {
            staleRetry.cancel(false);
        }

        Instant now = Instant.now();
        this.lastRunTime = now;
        String center = properties.getCenterLocation();
        double radius = properties.getRadiusMiles();
        String provider = properties.getPortalProvider();
        int maxPrice = properties.getMaxPrice();
        int minBedrooms = properties.getMinBedrooms();
        List<String> rawTypes = properties.getPropertyTypes();

        log.info("[{}] Initiating daily property fetch: center='{}', radius={} mi, provider='{}', maxPrice={}, minBeds={}",
            triggerSource, center, radius, provider, maxPrice, minBedrooms);

        if ("SCHEDULED".equals(triggerSource) || "MANUAL_TRIGGER".equals(triggerSource)) {
            this.deferredRetryCount.set(0);
        }

        List<String> types = (rawTypes != null && !rawTypes.isEmpty())
            ? rawTypes.stream().filter(t -> t != null && !t.isBlank()).toList()
            : null;
        if (types != null && types.isEmpty()) {
            types = null;
        }

        if (dailyScheduleConsolidator != null && scrapeJobCoordinator != null) {
            return executeConsolidatedFetch(triggerSource, now);
        }

        RightmoveScraperService.ScrapeJobStatus snapshot;
        synchronized (outcomeLock) {
            this.activeTriggerSource = triggerSource;
            this.expectedJobStartedAt.set(null);
            this.awaitingJobOutcome.set(false);
            try {
                snapshot = scraperService.startBackgroundScrape(
                    center,
                    radius,
                    provider,
                    types,
                    maxPrice,
                    minBedrooms
                );
            } catch (Exception ex) {
                this.awaitingJobOutcome.set(false);
                this.expectedJobStartedAt.set(null);
                this.lastStatus = String.format("Job failed to launch (%s) at %s: %s",
                    triggerSource, now, ex.getMessage());
                throw ex;
            }

            if (snapshot != null && snapshot.accepted()) {
                this.deferredRetryCount.set(0);
                this.expectedJobStartedAt.set(snapshot.startedAt());
                this.awaitingJobOutcome.set(true);
                this.lastStatus = String.format("Job started (%s) at %s", triggerSource, now);
                log.info("[{}] Daily property fetch successfully launched in background thread. Initial snapshot: {}",
                    triggerSource, snapshot.statusMessage());
            } else {
                String msg = snapshot != null ? snapshot.statusMessage() : "No status returned";
                this.lastStatus = String.format("Job skipped/rejected (%s) at %s: %s",
                    triggerSource, now, msg);
                log.warn("[{}] Daily property fetch could not start: {}", triggerSource, msg);
                if ("SCHEDULED".equals(triggerSource) || "SCHEDULED_RETRY".equals(triggerSource)) {
                    scheduleDeferredRetry();
                }
            }
        }

        return snapshot;
    }

    public List<DailyScheduleConsolidator.ConsolidatedSweep> previewConsolidatedSweeps() {
        List<DailyScheduleConsolidator.ScheduleSpec> specs = new ArrayList<>();

        String baseCenter = properties.getCenterLocation();
        double[] baseCoords = resolveCoords(baseCenter);
        specs.add(new DailyScheduleConsolidator.ScheduleSpec(
            "global-baseline",
            baseCenter,
            baseCoords[0],
            baseCoords[1],
            properties.getRadiusMiles(),
            properties.getPortalProvider(),
            properties.getPropertyTypes(),
            properties.getMaxPrice(),
            properties.getMinBedrooms()
        ));

        if (userScrapeScheduleService != null) {
            for (UserScrapeScheduleEntity row : userScrapeScheduleService.listEnabledSchedules()) {
                double[] coords = (row.getCenterLat() != null && row.getCenterLon() != null)
                    ? new double[]{row.getCenterLat(), row.getCenterLon()}
                    : userScrapeScheduleService.resolveCoordinates(row.getCenterLocation());
                specs.add(new DailyScheduleConsolidator.ScheduleSpec(
                    "user:" + row.getUserId(),
                    row.getCenterLocation(),
                    coords[0],
                    coords[1],
                    row.getRadiusMiles(),
                    row.getPortalProvider(),
                    userScrapeScheduleService.parsePropertyTypesJson(row.getPropertyTypesJson()),
                    row.getMaxPrice(),
                    row.getMinBedrooms()
                ));
            }
        }

        return dailyScheduleConsolidator != null
            ? dailyScheduleConsolidator.consolidate(specs)
            : List.of();
    }

    private RightmoveScraperService.ScrapeJobStatus executeConsolidatedFetch(String triggerSource, Instant now) {
        List<DailyScheduleConsolidator.ConsolidatedSweep> sweeps = previewConsolidatedSweeps();
        List<String> triggeredUserIds = new ArrayList<>();
        if (userScrapeScheduleService != null) {
            for (UserScrapeScheduleEntity row : userScrapeScheduleService.listEnabledSchedules()) {
                triggeredUserIds.add(row.getUserId());
            }
        }

        synchronized (outcomeLock) {
            this.activeTriggerSource = triggerSource;
            this.expectedJobStartedAt.set(null);
            this.awaitingJobOutcome.set(false);
            for (DailyScheduleConsolidator.ConsolidatedSweep sweep : sweeps) {
                scrapeJobCoordinator.enqueueSystemScheduleJob(
                    CurrentUser.LOCAL_ADMIN_ID,
                    sweep.centerLocation(),
                    sweep.radiusMiles(),
                    sweep.portalProvider(),
                    sweep.propertyTypes(),
                    sweep.maxPrice(),
                    sweep.minBedrooms()
                );
            }
            if (userScrapeScheduleService != null && !triggeredUserIds.isEmpty()) {
                userScrapeScheduleService.markTriggeredToday(triggeredUserIds, LocalDate.now(ZoneId.of("Europe/London")));
            }
            this.deferredRetryCount.set(0);
            this.lastStatus = String.format("Enqueued %d consolidated daily sweep(s) (%s) at %s",
                sweeps.size(), triggerSource, now);
            log.info("[{}] {}", triggerSource, this.lastStatus);
        }

        RightmoveScraperService.ScrapeJobStatus current = scraperService != null ? scraperService.getScrapeJobStatus() : null;
        if (current != null) {
            return new RightmoveScraperService.ScrapeJobStatus(
                current.running(), true, current.jobType(), current.state(),
                sweeps.isEmpty() ? current.targetCenter() : sweeps.get(0).centerLocation(),
                sweeps.isEmpty() ? current.targetRadiusMiles() : sweeps.get(0).radiusMiles(),
                current.currentCorridor(), current.corridorsCompleted(), current.corridorsTotal(),
                current.currentPage(), current.currentCorridorMaxPages(), current.totalPagesFetched(),
                current.currentListingId(), current.currentListingAddress(), current.currentStep(),
                current.currentImageIndex(), current.currentImageTotal(),
                current.newlyIndexedCount(), current.skippedExistingCount(),
                current.priceChangesDetectedCount(), current.failedItemCount(),
                current.totalIndexedCount(), current.startedAt(), current.finishedAt(),
                current.elapsedSeconds(), this.lastStatus,
                current.lastScrapedCenter(), current.lastScrapedRadiusMiles(),
                current.lastScrapedMaxPrice(), current.lastScrapedMinBedrooms(),
                current.lastScrapedPropertyTypes()
            );
        }
        return new RightmoveScraperService.ScrapeJobStatus(
            false, true, "SCRAPE_AND_INDEX", "QUEUED",
            sweeps.isEmpty() ? properties.getCenterLocation() : sweeps.get(0).centerLocation(),
            sweeps.isEmpty() ? properties.getRadiusMiles() : sweeps.get(0).radiusMiles(),
            "", 0, 0, 0, 0, 0, "", "", "Queued consolidated daily sweep",
            0, 0, 0, 0, 0, 0, 0L, "", "", 0L, this.lastStatus,
            "", 0.0, 0, 0, List.of()
        );
    }

    private double[] resolveCoords(String centerLocation) {
        if (stationCommuteService != null) {
            double[] resolved = stationCommuteService.resolveCenterCoordinates(centerLocation);
            if (resolved != null && resolved.length >= 2) {
                return resolved;
            }
        }
        if (userScrapeScheduleService != null) {
            return userScrapeScheduleService.resolveCoordinates(centerLocation);
        }
        return new double[]{55.8591, -4.2581};
    }

    private void scheduleDeferredRetry() {
        int attempt = deferredRetryCount.incrementAndGet();
        if (attempt > MAX_DEFERRED_RETRIES) {
            log.warn("Exhausted {} deferred scheduled fetch retries; will wait for next daily cron run.", MAX_DEFERRED_RETRIES);
            return;
        }
        long delay = Math.max(10L, retryDelayMs);
        log.info("Scheduling deferred daily fetch retry {}/{} in {} ms...", attempt, MAX_DEFERRED_RETRIES, delay);
        try {
            ScheduledFuture<?> next = retryExecutor.schedule(() -> {
                pendingRetryFuture.set(null);
                if (properties.isEnabled()) {
                    executeFetch("SCHEDULED_RETRY");
                }
            }, delay, TimeUnit.MILLISECONDS);
            ScheduledFuture<?> prev = pendingRetryFuture.getAndSet(next);
            if (prev != null) {
                prev.cancel(false);
            }
        } catch (Exception e) {
            log.debug("Deferred retry scheduling skipped: {}", e.getMessage());
        }
    }

    private void onScrapeStatusUpdate(RightmoveScraperService.ScrapeJobStatus status) {
        if (status == null || status.running()) {
            return;
        }
        synchronized (outcomeLock) {
            if (!awaitingJobOutcome.get()) {
                return;
            }
            String expectedStart = expectedJobStartedAt.get();
            if (expectedStart != null && !expectedStart.isBlank()
                    && status.startedAt() != null && !status.startedAt().isBlank()
                    && !expectedStart.equals(status.startedAt())) {
                return;
            }
            awaitingJobOutcome.set(false);
            expectedJobStartedAt.set(null);
            this.lastStatus = String.format("%s (%s) at %s: %s",
                status.state(), activeTriggerSource, Instant.now(), status.statusMessage());
        }
    }

    public void setRetryDelayMs(long retryDelayMs) {
        this.retryDelayMs = Math.max(10L, retryDelayMs);
    }

    // Valid runtime reconfiguration setters (note: cron requires context restart)
    public void setEnabled(boolean enabled) { properties.setEnabled(enabled); }
    public void setCenterLocation(String centerLocation) { properties.setCenterLocation(centerLocation); }
    public void setRadiusMiles(double radiusMiles) { properties.setRadiusMiles(radiusMiles); }
    public void setPortalProvider(String portalProvider) { properties.setPortalProvider(portalProvider); }
    public void setMaxPrice(int maxPrice) { properties.setMaxPrice(maxPrice); }
    public void setMinBedrooms(int minBedrooms) { properties.setMinBedrooms(minBedrooms); }
    public void setPropertyTypes(List<String> propertyTypes) { properties.setPropertyTypes(propertyTypes); }

    public boolean isEnabled() { return properties.isEnabled(); }
    public String getCronExpression() { return properties.getCron(); }
    public String getCenterLocation() { return properties.getCenterLocation(); }
    public double getRadiusMiles() { return properties.getRadiusMiles(); }
    public String getPortalProvider() { return properties.getPortalProvider(); }
    public int getMaxPrice() { return properties.getMaxPrice(); }
    public int getMinBedrooms() { return properties.getMinBedrooms(); }
    public List<String> getPropertyTypes() { return properties.getPropertyTypes(); }
    public Instant getLastRunTime() { return lastRunTime; }
    public String getLastStatus() { return lastStatus; }

    public record ScheduleInfo(
        boolean enabled,
        String cron,
        String centerLocation,
        double radiusMiles,
        String portalProvider,
        int maxPrice,
        int minBedrooms,
        List<String> propertyTypes,
        Instant lastRunTime,
        String lastStatus
    ) {}

    public ScheduleInfo getScheduleInfo() {
        return new ScheduleInfo(
            properties.isEnabled(),
            properties.getCron(),
            properties.getCenterLocation(),
            properties.getRadiusMiles(),
            properties.getPortalProvider(),
            properties.getMaxPrice(),
            properties.getMinBedrooms(),
            properties.getPropertyTypes(),
            lastRunTime,
            lastStatus
        );
    }
}
