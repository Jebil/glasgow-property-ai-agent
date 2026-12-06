package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Thread-safe atomic single-flight job state tracker with event-driven status push listeners (REF-01, REF-05, B4-09).
 * Uses an immutable JobState inside an AtomicReference so status snapshots are tear-free across all fields.
 */
@Component
public class ScrapeJobStateTracker {

    private static final Logger log = LoggerFactory.getLogger(ScrapeJobStateTracker.class);
    private static final long PROGRESS_THROTTLE_MS = 250L;

    public record JobState(
        boolean jobRunning,
        boolean cancelRequested,
        String jobType,
        String jobState,
        String targetCenter,
        double targetRadiusMiles,
        String currentCorridor,
        int corridorsCompleted,
        int corridorsTotal,
        int currentPage,
        int currentCorridorMaxPages,
        int totalPagesFetched,
        String currentListingId,
        String currentListingAddress,
        String currentStep,
        int currentImageIndex,
        int currentImageTotal,
        int newlyIndexedLive,
        int skippedExistingLive,
        int priceChangesDetectedLive,
        int failedItemsLive,
        long cachedTotalCount,
        String startedAtStr,
        String finishedAtStr,
        long jobStartEpochMs,
        long jobFinishEpochMs,
        String statusMessage,
        String lastScrapedCenter,
        double lastScrapedRadiusMiles,
        int lastScrapedMaxPrice,
        int lastScrapedMinBedrooms,
        List<String> lastScrapedPropertyTypes
    ) {
        static JobState initial(long totalCount) {
            return new JobState(
                false, false, "IDLE", "IDLE", "Glasgow Central", 15.0,
                "", 0, 0, 0, 0, 0, "", "",
                "Idle — ready to fetch", 0, 0, 0, 0, 0, 0, totalCount,
                "", "", 0L, 0L, "Idle — no background fetch running.",
                "", 0.0, 0, 0, List.of()
            );
        }

        RightmoveScraperService.ScrapeJobStatus toStatus(boolean accepted, String customMessage) {
            long endMs = jobRunning
                ? System.currentTimeMillis()
                : (jobFinishEpochMs > 0 ? jobFinishEpochMs : System.currentTimeMillis());
            long elapsedSec = jobStartEpochMs > 0 ? Math.max(0L, (endMs - jobStartEpochMs) / 1000L) : 0L;
            return new RightmoveScraperService.ScrapeJobStatus(
                jobRunning,
                accepted,
                jobType,
                jobState,
                targetCenter,
                targetRadiusMiles,
                currentCorridor,
                corridorsCompleted,
                corridorsTotal,
                currentPage,
                currentCorridorMaxPages,
                totalPagesFetched,
                currentListingId,
                currentListingAddress,
                currentStep,
                currentImageIndex,
                currentImageTotal,
                newlyIndexedLive,
                skippedExistingLive,
                priceChangesDetectedLive,
                failedItemsLive,
                cachedTotalCount,
                startedAtStr,
                finishedAtStr,
                elapsedSec,
                customMessage,
                lastScrapedCenter,
                lastScrapedRadiusMiles,
                lastScrapedMaxPrice,
                lastScrapedMinBedrooms,
                lastScrapedPropertyTypes
            );
        }
    }

    private record SequencedSnapshot(long seq, RightmoveScraperService.ScrapeJobStatus status) {}

    private final AtomicReference<JobState> stateRef;
    private final CopyOnWriteArrayList<Consumer<RightmoveScraperService.ScrapeJobStatus>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong lastBroadcastEpochMs = new AtomicLong(0L);
    private final AtomicLong broadcastSeq = new AtomicLong(0L);
    private final Object dispatchLock = new Object();
    private long lastDispatchedSeq = 0L;
    private final AtomicBoolean pendingTrailingBroadcast = new AtomicBoolean(false);
    private final ScheduledExecutorService coalesceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-progress-coalescer");
        t.setDaemon(true);
        return t;
    });

    public ScrapeJobStateTracker() {
        this.stateRef = new AtomicReference<>(JobState.initial(0L));
    }

    @Autowired
    public ScrapeJobStateTracker(IndexedPropertyRepository repository) {
        long initialCount = 0L;
        if (repository != null) {
            try {
                initialCount = repository.count();
            } catch (Exception e) {
                log.debug("Could not count initial properties for state tracker: {}", e.getMessage());
            }
        }
        this.stateRef = new AtomicReference<>(JobState.initial(initialCount));
    }

    @PreDestroy
    public void shutdown() {
        coalesceScheduler.shutdownNow();
    }

    public Runnable subscribe(Consumer<RightmoveScraperService.ScrapeJobStatus> listener) {
        if (listener == null) return () -> {};
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private SequencedSnapshot captureSequencedSnapshot() {
        synchronized (dispatchLock) {
            return new SequencedSnapshot(broadcastSeq.incrementAndGet(), getSnapshot());
        }
    }

    private void notifyListeners(boolean forceImmediate) {
        if (listeners.isEmpty()) return;
        if (forceImmediate) {
            pendingTrailingBroadcast.set(false);
            lastBroadcastEpochMs.set(System.currentTimeMillis());
            SequencedSnapshot sequenced = captureSequencedSnapshot();
            dispatchSnapshotToListeners(sequenced.seq(), sequenced.status());
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastBroadcastEpochMs.get();
        long elapsed = now - prev;
        if (elapsed >= PROGRESS_THROTTLE_MS && lastBroadcastEpochMs.compareAndSet(prev, now)) {
            pendingTrailingBroadcast.set(false);
            SequencedSnapshot sequenced = captureSequencedSnapshot();
            Thread.ofVirtual().name("sse-progress-push").start(() -> dispatchSnapshotToListeners(sequenced.seq(), sequenced.status()));
        } else if (pendingTrailingBroadcast.compareAndSet(false, true)) {
            long delay = Math.max(25L, PROGRESS_THROTTLE_MS - Math.max(0L, elapsed));
            try {
                coalesceScheduler.schedule(() -> {
                    if (pendingTrailingBroadcast.compareAndSet(true, false)) {
                        lastBroadcastEpochMs.set(System.currentTimeMillis());
                        SequencedSnapshot sequenced = captureSequencedSnapshot();
                        dispatchSnapshotToListeners(sequenced.seq(), sequenced.status());
                    }
                }, delay, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                pendingTrailingBroadcast.set(false);
                log.debug("Coalesced SSE notification scheduling skipped: {}", e.getMessage());
            }
        }
    }

    private void dispatchSnapshotToListeners(long seq, RightmoveScraperService.ScrapeJobStatus snapshot) {
        synchronized (dispatchLock) {
            if (seq < lastDispatchedSeq) {
                return;
            }
            lastDispatchedSeq = seq;
        }
        for (Consumer<RightmoveScraperService.ScrapeJobStatus> listener : listeners) {
            try {
                listener.accept(snapshot);
            } catch (Exception ex) {
                log.debug("SSE listener callback exception: {}", ex.getMessage());
            }
        }
    }

    public void forceBroadcast() {
        notifyListeners(true);
    }

    public boolean isJobRunning() {
        return stateRef.get().jobRunning();
    }

    public boolean isCancelRequested() {
        return stateRef.get().cancelRequested();
    }

    public boolean tryAcquireJobLock() {
        while (true) {
            JobState cur = stateRef.get();
            if (cur.jobRunning()) {
                return false;
            }
            JobState next = new JobState(
                true, false, cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
                cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
            if (stateRef.compareAndSet(cur, next)) {
                return true;
            }
        }
    }

    public void releaseJobLock() {
        final boolean[] wasRunning = {false};
        stateRef.updateAndGet(cur -> {
            wasRunning[0] = cur.jobRunning();
            if (!cur.jobRunning()) {
                return cur;
            }
            String type = cur.jobType() != null ? cur.jobType() : "IDLE";
            boolean isMaintenance = "IDLE".equals(type)
                || "STARTUP_UPGRADE".equals(type)
                || "METADATA_RECONCILE".equals(type)
                || "VECTOR_EMBED_BATCH".equals(type)
                || type.startsWith("MAINTENANCE_");
            if (isMaintenance) {
                long finishMs = System.currentTimeMillis();
                return new JobState(
                    false, false, "IDLE", "IDLE", cur.targetCenter(), cur.targetRadiusMiles(),
                    "", 0, 0, 0, 0, 0, "", "",
                    "Idle — ready to fetch", 0, 0, 0, 0, 0, 0,
                    cur.cachedTotalCount(), cur.startedAtStr(), Instant.now().toString(),
                    cur.jobStartEpochMs(), finishMs, "Idle — no background fetch running.",
                    cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                    cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
                );
            }
            boolean stuckRunning = "RUNNING".equalsIgnoreCase(cur.jobState());
            String nextState = stuckRunning ? "FAILED" : cur.jobState();
            String nextMsg = stuckRunning && (cur.statusMessage() == null || cur.statusMessage().toLowerCase(Locale.ROOT).contains("started"))
                ? "Background job exited unexpectedly before completion."
                : cur.statusMessage();
            return new JobState(
                false, false, cur.jobType(), nextState, cur.targetCenter(), cur.targetRadiusMiles(),
                cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
                cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), stuckRunning ? Instant.now().toString() : cur.finishedAtStr(),
                cur.jobStartEpochMs(), stuckRunning ? System.currentTimeMillis() : cur.jobFinishEpochMs(), nextMsg,
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        if (wasRunning[0]) {
            notifyListeners(true);
        }
    }

    public void cancelJob() {
        JobState updated = stateRef.updateAndGet(cur -> {
            if (!cur.jobRunning()) {
                return cur;
            }
            return new JobState(
                cur.jobRunning(), true, cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
                cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(),
                "Cancellation requested by user... terminating background worker.",
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        if (updated.cancelRequested()) {
            log.info("Cancellation requested for background job '{}'", updated.jobType());
            notifyListeners(true);
        }
    }

    public RightmoveScraperService.ScrapeJobStatus buildRejectedSnapshot(String rejectMsg) {
        return stateRef.get().toStatus(false, rejectMsg);
    }

    public RightmoveScraperService.ScrapeJobStatus getSnapshot() {
        JobState s = stateRef.get();
        return s.toStatus(true, s.statusMessage());
    }

    public RightmoveScraperService.ScrapeJobStatus buildSnapshot(boolean accepted, String customMessage) {
        return stateRef.get().toStatus(accepted, customMessage);
    }

    public String getJobType() { return stateRef.get().jobType(); }
    public String getTargetCenter() { return stateRef.get().targetCenter(); }
    public double getTargetRadiusMiles() { return stateRef.get().targetRadiusMiles(); }
    public int getCurrentPage() { return stateRef.get().currentPage(); }
    public int getCurrentCorridorMaxPages() { return stateRef.get().currentCorridorMaxPages(); }
    public int getTotalPagesFetched() { return stateRef.get().totalPagesFetched(); }
    public int getNewlyIndexedCount() { return stateRef.get().newlyIndexedLive(); }
    public int getSkippedExistingCount() { return stateRef.get().skippedExistingLive(); }
    public int getPriceChangesDetectedCount() { return stateRef.get().priceChangesDetectedLive(); }

    public RightmoveScraperService.ScrapeJobStatus beginScrapeJob(
            String resolvedCenter,
            double resolvedRadius,
            String resolvedProvider,
            String filterDesc) {
        String step = "Starting multi-page portal fetch around " + resolvedCenter + " (" + resolvedRadius + " mi via " + resolvedProvider + filterDesc + ")...";
        String msg = String.format(Locale.ROOT,
            "Background multi-page fetch & local indexing started for '%s' (%.1f mi radius via %s%s)...",
            resolvedCenter, resolvedRadius, resolvedProvider, filterDesc);
        long nowMs = System.currentTimeMillis();
        String nowStr = Instant.now().toString();

        stateRef.updateAndGet(cur -> new JobState(
            true, false, "SCRAPE_AND_INDEX", "RUNNING", resolvedCenter, resolvedRadius,
            "Initializing...", 0, 1, 1, 1, 0, "", "",
            step, 0, 0, 0, 0, 0, 0, cur.cachedTotalCount(),
            nowStr, "", nowMs, 0L, msg,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
        return getSnapshot();
    }

    public RightmoveScraperService.ScrapeJobStatus beginReanalyzeJob(int planned, boolean onlyFailed) {
        String corridor = onlyFailed ? "Local DB Re-Scan (Failed/Heuristic Only)" : "Local PostgreSQL Re-Scan";
        String step = "Starting local image download & Ollama Vision re-scan across " + planned + " DB properties"
            + (onlyFailed ? " (failed/heuristic only)" : "") + "...";
        String msg = "Background LLM Vision re-scan started across " + planned + " local DB properties...";
        long nowMs = System.currentTimeMillis();
        String nowStr = Instant.now().toString();

        stateRef.updateAndGet(cur -> new JobState(
            true, false, "REANALYZE_LLM", "RUNNING", cur.targetCenter(), cur.targetRadiusMiles(),
            corridor, 0, Math.max(1, planned), cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            "", "", step, 0, 0, 0, 0, 0, 0, cur.cachedTotalCount(),
            nowStr, "", nowMs, 0L, msg,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
        return getSnapshot();
    }

    public RightmoveScraperService.ScrapeJobStatus beginMaintenanceJob(
            String jobType,
            String stepMessage,
            String statusMessage) {
        String resolvedType = (jobType == null || jobType.isBlank()) ? "MAINTENANCE" : jobType.trim();
        String resolvedStep = (stepMessage == null || stepMessage.isBlank())
            ? "Running background maintenance..." : stepMessage;
        String resolvedStatus = (statusMessage == null || statusMessage.isBlank())
            ? resolvedStep : statusMessage;
        long nowMs = System.currentTimeMillis();
        String nowStr = Instant.now().toString();
        stateRef.updateAndGet(cur -> new JobState(
            true, false, resolvedType, "RUNNING", cur.targetCenter(), cur.targetRadiusMiles(),
            "", 0, 0, 0, 0, 0, "", "",
            resolvedStep, 0, 0, 0, 0, 0, 0, cur.cachedTotalCount(),
            nowStr, "", nowMs, 0L, resolvedStatus,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
        return getSnapshot();
    }

    public RightmoveScraperService.ScrapeJobStatus beginMaintenanceClearJob() {
        return beginMaintenanceJob(
            "MAINTENANCE_CLEAR",
            "Clearing indexed database & local downloaded media...",
            "Clearing property database & downloaded media..."
        );
    }

    public void recordScrapeEnvelope(String centerLocation, double radiusMiles, List<String> propertyTypes, int maxPrice, int minBedrooms) {
        String resolvedCenter = (centerLocation == null || centerLocation.isBlank()) ? "Glasgow Central" : centerLocation.trim();
        double resolvedRadius = radiusMiles > 0 ? radiusMiles : 15.0;
        int resolvedMax = maxPrice > 0 ? maxPrice : 5_000_000;
        int resolvedBeds = minBedrooms > 0 ? minBedrooms : 1;
        List<String> resolvedTypes = (propertyTypes == null || propertyTypes.isEmpty())
            ? List.of("Detached", "Semi-Detached", "Terraced", "Bungalow", "Flat")
            : List.copyOf(PortalListingCandidate.buildAllowedTypeSet(propertyTypes));

        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            resolvedCenter, resolvedRadius, resolvedMax, resolvedBeds, resolvedTypes
        ));
        notifyListeners(false);
    }

    public void initCorridors(int total) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), 0, Math.max(1, total),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void resetCorridorPagination() {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            1, 0, cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
    }

    public void updateCorridorPageStart(String portalLabel, String corridorName, int corridorOneBased, int totalCorridors, int humanPage) {
        stateRef.updateAndGet(cur -> {
            String pageBadge = cur.currentCorridorMaxPages() > 0
                ? humanPage + "/" + cur.currentCorridorMaxPages()
                : String.valueOf(humanPage);
            String corr = corridorName + " (" + corridorOneBased + "/" + totalCorridors + " • page " + pageBadge + ")";
            boolean hasActiveListing = cur.currentListingId() != null && !cur.currentListingId().isBlank();
            String step = hasActiveListing
                ? cur.currentStep()
                : "Fetching " + portalLabel + " search results for '" + corridorName + "' — page " + pageBadge + "...";
            String msg = hasActiveListing
                ? cur.statusMessage()
                : String.format(Locale.ROOT,
                    "Scanning %s %s • +%d newly indexed%s • %d pages read",
                    portalLabel, corr, cur.newlyIndexedLive(),
                    cur.skippedExistingLive() > 0 ? " (" + cur.skippedExistingLive() + " existing skipped)" : "",
                    cur.totalPagesFetched());
            return new JobState(
                cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                corr, cur.corridorsCompleted(), totalCorridors,
                humanPage, cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(), step,
                cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(), msg,
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        notifyListeners(false);
    }

    public void incrementPagesFetched() {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched() + 1,
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void updateDiscoveryPageStart(
            String portalLabel,
            String corridorName,
            int corridorOneBased,
            int totalCorridors,
            int humanPage,
            int discoveredQueuedSoFar) {
        stateRef.updateAndGet(cur -> {
            String pageBadge = cur.currentCorridorMaxPages() > 0
                ? humanPage + "/" + cur.currentCorridorMaxPages()
                : String.valueOf(humanPage);
            String corr = corridorName + " (" + corridorOneBased + "/" + totalCorridors + " • page " + pageBadge + ")";
            String step = "Phase 1/2 (Discovery): Reading " + portalLabel + " '" + corridorName
                + "' page " + pageBadge + " (" + discoveredQueuedSoFar + " new queued)...";
            String msg = String.format(Locale.ROOT,
                "Phase 1/2 — Scanning %s %s • %d queued for AI%s • %d pages read",
                portalLabel, corr, discoveredQueuedSoFar,
                cur.skippedExistingLive() > 0 ? " (" + cur.skippedExistingLive() + " existing checked)" : "",
                cur.totalPagesFetched());
            return new JobState(
                cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                corr, cur.corridorsCompleted(), totalCorridors,
                humanPage, cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(), step,
                cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(), msg,
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        notifyListeners(false);
    }

    public void beginProcessingQueue(int totalQueued) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            "Queue 0/" + totalQueued, 0, totalQueued,
            0, 0, cur.totalPagesFetched(),
            "", "",
            "Phase 2/2 (Queue): Preparing 1/" + totalQueued + " discovered listings for Vision/LLM...",
            0, 0, cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(),
            String.format(Locale.ROOT, "Phase 1 discovery complete — processing %d queued listings with local Vision/LLM...", totalQueued),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void updateQueuedListingStart(
            int queueIdxOneBased,
            int queueTotal,
            String listingId,
            String address,
            String corridorName,
            String stepMsg) {
        stateRef.updateAndGet(cur -> {
            String corr = "Queue " + queueIdxOneBased + "/" + queueTotal + " • " + corridorName;
            String msg = String.format(Locale.ROOT,
                "Phase 2/2 — Processing queue %d/%d: %s (%s) • +%d saved",
                queueIdxOneBased, queueTotal, listingId, address, cur.newlyIndexedLive());
            return new JobState(
                cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                corr, cur.corridorsCompleted(), queueTotal,
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                listingId, address, stepMsg, 0, 0, cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(), msg,
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        notifyListeners(false);
    }

    public void updateEstimatedMaxPages(String corridorName, int corridorOneBased, int totalCorridors, int humanPage, int estPages) {
        int safeEstPages = Math.max(humanPage, estPages);
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            corridorName + " (" + corridorOneBased + "/" + totalCorridors + " • page " + humanPage + "/" + safeEstPages + ")",
            cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), safeEstPages, cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void markCorridorCompleted(int completedCount) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), completedCount, cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void updateListingStart(String listingId, String address, int humanPage, String stepMsg) {
        stateRef.updateAndGet(cur -> {
            String msg = String.format(Locale.ROOT,
                "Indexing %s (%s) • page %d%s • +%d saved so far",
                listingId, address, humanPage,
                (cur.currentCorridorMaxPages() > 0 ? "/" + cur.currentCorridorMaxPages() : ""),
                cur.newlyIndexedLive());
            return new JobState(
                cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                listingId, address, stepMsg, 0, 0, cur.newlyIndexedLive(),
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(), msg,
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        notifyListeners(false);
    }

    public void updateMediaProgress(int currentImg, int totalImgs, String stepMsg) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), stepMsg,
            currentImg, totalImgs, cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void onListingSaved(String listingId, String address) {
        stateRef.updateAndGet(cur -> {
            int liveAdded = cur.newlyIndexedLive() + 1;
            return new JobState(
                cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
                cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
                cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
                cur.currentListingId(), cur.currentListingAddress(),
                "Saved " + listingId + " (" + address + ") to local PostgreSQL",
                cur.currentImageIndex(), cur.currentImageTotal(), liveAdded,
                cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
                cur.cachedTotalCount() + 1, cur.startedAtStr(), cur.finishedAtStr(),
                cur.jobStartEpochMs(), cur.jobFinishEpochMs(),
                String.format(Locale.ROOT, "Indexed +%d new properties into local DB (latest: %s — %s)", liveAdded, listingId, address),
                cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
                cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
            );
        });
        notifyListeners(true);
    }

    public void updateReanalysisItemStart(int zeroBasedIdx, int limit, String listingId, String address) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            "DB Property " + (zeroBasedIdx + 1) + "/" + limit,
            cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            listingId, address,
            "Downloading/verifying media for " + listingId + " (" + (zeroBasedIdx + 1) + "/" + limit + ")...",
            0, 0, cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void onReanalysisItemSaved(int updatedCount, int completedCount, int limit, int totalImagesDownloaded) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), completedCount, cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), updatedCount,
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(),
            String.format(Locale.ROOT, "Re-scanned %d/%d local DB properties (%d images verified)", updatedCount, limit, totalImagesDownloaded),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void incrementSkippedExisting() {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive() + 1, cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void incrementPriceChangesDetected() {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive() + 1, cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void incrementFailedItems() {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive() + 1,
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void setStatusMessage(String message) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), message,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void completeJob(String stepSummary, String finalStatusMessage) {
        long finishMs = System.currentTimeMillis();
        String finishStr = Instant.now().toString();
        stateRef.updateAndGet(cur -> new JobState(
            false, false, cur.jobType(), "COMPLETED", cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            "", "", stepSummary, 0, 0, cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), finishStr,
            cur.jobStartEpochMs(), finishMs, finalStatusMessage,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void cancelCompleteJob(String stepSummary, String finalStatusMessage) {
        long finishMs = System.currentTimeMillis();
        String finishStr = Instant.now().toString();
        stateRef.updateAndGet(cur -> new JobState(
            false, false, cur.jobType(), "CANCELLED", cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            "", "", stepSummary, 0, 0, cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), finishStr,
            cur.jobStartEpochMs(), finishMs, finalStatusMessage,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void failJob(String errorPrefix, String errorMsg) {
        long finishMs = System.currentTimeMillis();
        String finishStr = Instant.now().toString();
        stateRef.updateAndGet(cur -> new JobState(
            false, false, cur.jobType(), "FAILED", cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), "Failed: " + errorMsg,
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            cur.cachedTotalCount(), cur.startedAtStr(), finishStr,
            cur.jobStartEpochMs(), finishMs, errorPrefix + errorMsg,
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(true);
    }

    public void resetCachedCount(long count) {
        stateRef.updateAndGet(cur -> new JobState(
            cur.jobRunning(), cur.cancelRequested(), cur.jobType(), cur.jobState(), cur.targetCenter(), cur.targetRadiusMiles(),
            cur.currentCorridor(), cur.corridorsCompleted(), cur.corridorsTotal(),
            cur.currentPage(), cur.currentCorridorMaxPages(), cur.totalPagesFetched(),
            cur.currentListingId(), cur.currentListingAddress(), cur.currentStep(),
            cur.currentImageIndex(), cur.currentImageTotal(), cur.newlyIndexedLive(),
            cur.skippedExistingLive(), cur.priceChangesDetectedLive(), cur.failedItemsLive(),
            count, cur.startedAtStr(), cur.finishedAtStr(),
            cur.jobStartEpochMs(), cur.jobFinishEpochMs(), cur.statusMessage(),
            cur.lastScrapedCenter(), cur.lastScrapedRadiusMiles(), cur.lastScrapedMaxPrice(),
            cur.lastScrapedMinBedrooms(), cur.lastScrapedPropertyTypes()
        ));
        notifyListeners(false);
    }

    public void resetStateOnDatabaseClear() {
        stateRef.updateAndGet(cur -> new JobState(
            false, false, "IDLE", "IDLE", "Glasgow Central", 15.0,
            "", 0, 0, 0, 0, 0, "", "",
            "Idle — database cleared", 0, 0, 0, 0, 0, 0, 0L,
            "", "", 0L, 0L, "Database cleared — 0 properties indexed.",
            "", 0.0, 0, 0, List.of()
        ));
        notifyListeners(true);
    }
}
