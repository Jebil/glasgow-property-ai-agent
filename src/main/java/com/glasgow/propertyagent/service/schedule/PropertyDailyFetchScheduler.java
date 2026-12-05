package com.glasgow.propertyagent.service.schedule;

import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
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
