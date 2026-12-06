package com.glasgow.propertyagent.service.scraping;

import com.glasgow.propertyagent.entity.ScrapeCoverageEnvelopeEntity;
import com.glasgow.propertyagent.entity.ScrapeJobRequestEntity;
import com.glasgow.propertyagent.repository.ScrapeCoverageEnvelopeRepository;
import com.glasgow.propertyagent.repository.ScrapeJobRequestRepository;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.schedule.UserScrapeScheduleService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Milestone 3: Multi-user outer scrape job queue coordinator and coverage ledger.
 * Ensures at most 1 scrape job runs globally at a time via a single serial dispatcher,
 * enforces coverage-gated queueing and <= 25 mi radius caps for standard USER accounts,
 * and allows unrestricted queueing for ADMIN accounts.
 */
@Service
public class ScrapeJobCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ScrapeJobCoordinator.class);

    public static final double USER_MAX_RADIUS_MILES = 25.0;
    public static final double ADMIN_MAX_RADIUS_MILES = 50.0;
    private static final double RADIUS_TOLERANCE_MILES = 0.05;
    private static final double GLASGOW_CENTRAL_LAT = 55.8591;
    private static final double GLASGOW_CENTRAL_LON = -4.2581;

    private static final List<String> ALL_VALID_TYPES_LOWER = List.of(
        "detached", "semi-detached", "terraced", "bungalow", "flat"
    );
    private static final List<String> ACTIVE_STATUSES = List.of(
        ScrapeJobRequestEntity.STATUS_QUEUED,
        ScrapeJobRequestEntity.STATUS_RUNNING
    );
    private static final List<String> TERMINAL_STATUSES = List.of(
        ScrapeJobRequestEntity.STATUS_COMPLETED,
        ScrapeJobRequestEntity.STATUS_FAILED,
        ScrapeJobRequestEntity.STATUS_CANCELLED
    );

    public record ScrapeSubmitRequest(
        String centerLocation,
        double radiusMiles,
        String portalProvider,
        List<String> propertyTypes,
        int maxPrice,
        int minBedrooms
    ) {}

    public record CoverageCheckResult(
        boolean covered,
        Instant coveredAt,
        String coveredByLabel,
        Long coveringJobId,
        double userMaxRadiusMiles,
        boolean radiusExceedsUserLimit
    ) {}

    public record AnonymizedJobView(
        Long jobId,
        String status,
        String centerLocation,
        double radiusMiles,
        String portalProvider,
        String ownerLabel,
        boolean isMine,
        String source,
        int queuePosition,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        int newlyIndexedCount,
        String resultSummary
    ) {}

    public record ScrapeJobsSnapshot(
        AnonymizedJobView activeJob,
        List<AnonymizedJobView> queuedJobs,
        int queuedCount,
        AnonymizedJobView myJob,
        List<AnonymizedJobView> recentCompleted
    ) {}

    public record SubmitOutcome(
        HttpStatus httpStatus,
        boolean accepted,
        boolean alreadyCovered,
        boolean userLimitReached,
        Long jobId,
        int queuePosition,
        Instant coveredAt,
        String coveredByLabel,
        String message,
        ScrapeJobsSnapshot queueSnapshot
    ) {}

    private final ScrapeJobRequestRepository jobRepository;
    private final ScrapeCoverageEnvelopeRepository coverageRepository;
    private final RightmoveScraperService scraperService;
    private final StationCommuteService stationService;
    private final ObjectMapper objectMapper;
    private final int coverageFreshnessHours;
    private final boolean dispatcherEnabled;

    private final Object queueLock = new Object();
    private final Object signalLock = new Object();
    private final CopyOnWriteArrayList<Runnable> queueListeners = new CopyOnWriteArrayList<>();

    // In-memory fallbacks when instantiated without Spring Data JPA repositories
    private final List<ScrapeJobRequestEntity> fallbackJobs = new ArrayList<>();
    private final List<ScrapeCoverageEnvelopeEntity> fallbackCoverages = new ArrayList<>();
    private final AtomicLong fallbackJobIdSeq = new AtomicLong(1L);
    private final AtomicLong fallbackCoverageIdSeq = new AtomicLong(1L);

    private volatile boolean running = true;
    private volatile Thread dispatcherThread;
    private volatile UserScrapeScheduleService userScrapeScheduleService;

    @Autowired(required = false)
    public void setUserScrapeScheduleService(UserScrapeScheduleService userScrapeScheduleService) {
        this.userScrapeScheduleService = userScrapeScheduleService;
    }

    @Autowired
    public ScrapeJobCoordinator(
            ScrapeJobRequestRepository jobRepository,
            ScrapeCoverageEnvelopeRepository coverageRepository,
            RightmoveScraperService scraperService,
            StationCommuteService stationService,
            ObjectMapper objectMapper,
            @Value("${property-agent.scrape.coverage-freshness-hours:24}") int coverageFreshnessHours,
            @Value("${property-agent.scrape.dispatcher-enabled:true}") boolean dispatcherEnabled) {
        this.jobRepository = jobRepository;
        this.coverageRepository = coverageRepository;
        this.scraperService = scraperService;
        this.stationService = stationService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.coverageFreshnessHours = Math.max(1, coverageFreshnessHours);
        this.dispatcherEnabled = dispatcherEnabled;
    }

    /**
     * Convenience constructor for standalone unit tests without PostgreSQL/JPA.
     */
    public ScrapeJobCoordinator(
            RightmoveScraperService scraperService,
            StationCommuteService stationService,
            ObjectMapper objectMapper,
            boolean startDispatcher) {
        this(null, null, scraperService, stationService, objectMapper, 24, false);
        if (startDispatcher) {
            startDispatcherThread();
        }
    }

    @PostConstruct
    public void init() {
        recoverStaleJobsOnStartup();
        if (dispatcherEnabled) {
            startDispatcherThread();
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        synchronized (signalLock) {
            signalLock.notifyAll();
        }
        Thread t = dispatcherThread;
        if (t != null) {
            t.interrupt();
        }
    }

    public int recoverStaleJobsOnStartup() {
        int innerRecovered = scraperService != null ? scraperService.recoverStaleQueueItems() : 0;
        int outerRecovered = 0;
        synchronized (queueLock) {
            if (jobRepository != null) {
                outerRecovered = jobRepository.recoverStaleRunningJobs();
            } else {
                for (ScrapeJobRequestEntity job : fallbackJobs) {
                    if (ScrapeJobRequestEntity.STATUS_RUNNING.equals(job.getStatus())) {
                        job.setStatus(ScrapeJobRequestEntity.STATUS_QUEUED);
                        job.setStartedAt(null);
                        outerRecovered++;
                    }
                }
            }
        }
        if (innerRecovered > 0 || outerRecovered > 0) {
            log.info("Startup crash recovery: restored {} inner scrape_queue items and {} outer RUNNING scrape_job_requests to QUEUED.",
                innerRecovered, outerRecovered);
        }
        return outerRecovered;
    }

    public void startDispatcherThread() {
        if (dispatcherThread != null && dispatcherThread.isAlive()) {
            return;
        }
        running = true;
        dispatcherThread = Thread.ofVirtual().name("scrape-job-dispatcher").start(this::dispatchLoop);
    }

    public Runnable subscribeQueueUpdates(Runnable listener) {
        if (listener == null) return () -> {};
        queueListeners.add(listener);
        return () -> queueListeners.remove(listener);
    }

    private void notifyQueueListeners() {
        for (Runnable listener : queueListeners) {
            try {
                listener.run();
            } catch (Exception e) {
                log.debug("Queue listener callback note: {}", e.getMessage());
            }
        }
    }

    private void wakeDispatcher() {
        synchronized (signalLock) {
            signalLock.notifyAll();
        }
    }

    // ------------------------------------------------------------------ submission & coverage

    public SubmitOutcome submitScrapeRequest(CurrentUser user, ScrapeSubmitRequest rawReq, boolean force) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        boolean isAdmin = actor.isAdmin();

        String center = normalizeCenter(rawReq != null ? rawReq.centerLocation() : null);
        double requestedRadius = rawReq != null && Double.isFinite(rawReq.radiusMiles()) && rawReq.radiusMiles() > 0
            ? rawReq.radiusMiles()
            : 15.0;
        if (!isAdmin && requestedRadius > USER_MAX_RADIUS_MILES) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                "Search radius %.1f mi exceeds the %.0f mi limit for standard users.", requestedRadius, USER_MAX_RADIUS_MILES));
        }
        double effectiveRadius = Math.max(0.5, Math.min(isAdmin ? ADMIN_MAX_RADIUS_MILES : USER_MAX_RADIUS_MILES, requestedRadius));
        String provider = normalizeProvider(rawReq != null ? rawReq.portalProvider() : null);
        List<String> types = normalizePropertyTypes(rawReq != null ? rawReq.propertyTypes() : null);
        int maxPrice = rawReq != null ? Math.max(0, rawReq.maxPrice()) : 0;
        int minBedrooms = rawReq != null ? Math.max(0, rawReq.minBedrooms()) : 0;

        double[] coords = resolveCoordinates(center);

        ScrapeJobRequestEntity created;
        int position;
        ScrapeJobsSnapshot snapshot;

        synchronized (queueLock) {
            if (!isAdmin) {
                if (hasActiveUserLimitedJob(actor.userId())) {
                    snapshot = buildSnapshotLocked(actor);
                    return new SubmitOutcome(
                        HttpStatus.CONFLICT,
                        false,
                        false,
                        true,
                        snapshot.myJob() != null ? snapshot.myJob().jobId() : null,
                        snapshot.myJob() != null ? snapshot.myJob().queuePosition() : 0,
                        null,
                        null,
                        "You already have an active or queued scrape job. Wait for it to finish or cancel it before queueing another.",
                        snapshot
                    );
                }

                CoverageCheckResult coverage = checkCoverageLocked(actor, center, coords[0], coords[1], effectiveRadius, provider, types, maxPrice, minBedrooms);
                if (coverage.covered()) {
                    snapshot = buildSnapshotLocked(actor);
                    return new SubmitOutcome(
                        HttpStatus.OK,
                        false,
                        true,
                        false,
                        coverage.coveringJobId(),
                        0,
                        coverage.coveredAt(),
                        coverage.coveredByLabel(),
                        "Your search area and filters are already covered by recent portal data (" + coverage.coveredByLabel() + "). Ranking local database immediately.",
                        snapshot
                    );
                }
            }

            created = enqueueEntityLocked(
                actor.userId(),
                isAdmin,
                isAdmin ? ScrapeJobRequestEntity.SOURCE_ADMIN : ScrapeJobRequestEntity.SOURCE_MANUAL,
                center,
                coords[0],
                coords[1],
                effectiveRadius,
                provider,
                types,
                maxPrice,
                minBedrooms
            );
            snapshot = buildSnapshotLocked(actor);
            position = findPositionInSnapshot(snapshot, created.getJobId());
        }

        wakeDispatcher();
        notifyQueueListeners();

        if (userScrapeScheduleService != null) {
            try {
                userScrapeScheduleService.syncOnWidenedScrape(
                    actor, center, effectiveRadius, provider, types, maxPrice, minBedrooms
                );
            } catch (Exception ex) {
                log.debug("Could not sync daily schedule for user {}: {}", actor.userId(), ex.getMessage());
            }
        }

        String msg = position <= 1 && (snapshot.activeJob() == null || Objects.equals(snapshot.activeJob().jobId(), created.getJobId()))
            ? String.format(Locale.ROOT, "Scrape job #%d started for '%s' (%.1f mi via %s).", created.getJobId(), center, effectiveRadius, provider)
            : String.format(Locale.ROOT, "Scrape job #%d queued at position #%d for '%s' (%.1f mi via %s).", created.getJobId(), Math.max(1, position), center, effectiveRadius, provider);

        return new SubmitOutcome(
            HttpStatus.ACCEPTED,
            true,
            false,
            false,
            created.getJobId(),
            position,
            null,
            null,
            msg,
            snapshot
        );
    }

    /**
     * System/scheduler entry point (reused by Milestone 4 consolidated daily runs).
     */
    public ScrapeJobRequestEntity enqueueSystemScheduleJob(
            String ownerUserId,
            String centerLocation,
            double radiusMiles,
            String provider,
            List<String> propertyTypes,
            int maxPrice,
            int minBedrooms) {
        String uid = (ownerUserId == null || ownerUserId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : ownerUserId;
        String center = normalizeCenter(centerLocation);
        double[] coords = resolveCoordinates(center);
        double rad = Math.max(0.5, Math.min(ADMIN_MAX_RADIUS_MILES, radiusMiles > 0 ? radiusMiles : 15.0));
        ScrapeJobRequestEntity entity;
        synchronized (queueLock) {
            entity = enqueueEntityLocked(
                uid,
                true,
                ScrapeJobRequestEntity.SOURCE_DAILY_SCHEDULE,
                center,
                coords[0],
                coords[1],
                rad,
                normalizeProvider(provider),
                normalizePropertyTypes(propertyTypes),
                Math.max(0, maxPrice),
                Math.max(0, minBedrooms)
            );
        }
        wakeDispatcher();
        notifyQueueListeners();
        return entity;
    }

    public CoverageCheckResult checkCoverage(CurrentUser user, ScrapeSubmitRequest rawReq) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        String center = normalizeCenter(rawReq != null ? rawReq.centerLocation() : null);
        double requestedRadius = rawReq != null && Double.isFinite(rawReq.radiusMiles()) && rawReq.radiusMiles() > 0
            ? rawReq.radiusMiles()
            : 15.0;
        boolean exceedsLimit = !actor.isAdmin() && requestedRadius > USER_MAX_RADIUS_MILES;
        double effectiveRadius = Math.max(0.5, Math.min(ADMIN_MAX_RADIUS_MILES, requestedRadius));
        double[] coords = resolveCoordinates(center);
        synchronized (queueLock) {
            return checkCoverageLocked(
                actor,
                center,
                coords[0],
                coords[1],
                effectiveRadius,
                normalizeProvider(rawReq != null ? rawReq.portalProvider() : null),
                normalizePropertyTypes(rawReq != null ? rawReq.propertyTypes() : null),
                rawReq != null ? Math.max(0, rawReq.maxPrice()) : 0,
                rawReq != null ? Math.max(0, rawReq.minBedrooms()) : 0
            );
        }
    }

    public ScrapeJobsSnapshot getQueueSnapshotForUser(CurrentUser user) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        synchronized (queueLock) {
            return buildSnapshotLocked(actor);
        }
    }

    public AnonymizedJobView cancelJob(CurrentUser user, Long jobId) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        if (jobId == null || jobId <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Scrape job not found.");
        }
        boolean wakeNeeded = false;
        boolean cancelRunningWorker = false;
        ScrapeJobRequestEntity job;

        synchronized (queueLock) {
            job = findJobByIdLocked(jobId);
            if (job == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Scrape job #" + jobId + " not found.");
            }
            if (!actor.isAdmin() && !Objects.equals(actor.userId(), job.getRequestedByUserId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You can only cancel your own scrape jobs.");
            }
            if (ScrapeJobRequestEntity.STATUS_QUEUED.equals(job.getStatus())) {
                job.setStatus(ScrapeJobRequestEntity.STATUS_CANCELLED);
                job.setFinishedAt(Instant.now());
                job.setResultSummary("Cancelled while waiting in queue.");
                saveJobLocked(job);
                wakeNeeded = true;
            } else if (ScrapeJobRequestEntity.STATUS_RUNNING.equals(job.getStatus())) {
                job.setResultSummary("Cancellation requested by " + (actor.isAdmin() ? "admin" : "owner") + ".");
                saveJobLocked(job);
                cancelRunningWorker = true;
            }
        }

        if (cancelRunningWorker && scraperService != null) {
            scraperService.cancelJob();
        }
        if (wakeNeeded || cancelRunningWorker) {
            wakeDispatcher();
            notifyQueueListeners();
        }
        return toAnonymizedView(job, actor, 0);
    }

    public boolean cancelActiveJob(CurrentUser user) {
        CurrentUser actor = user != null ? user : CurrentUser.localAdmin();
        Long runningJobId = null;
        synchronized (queueLock) {
            for (ScrapeJobRequestEntity j : loadActiveJobsLocked()) {
                if (ScrapeJobRequestEntity.STATUS_RUNNING.equals(j.getStatus())) {
                    if (!actor.isAdmin() && !Objects.equals(actor.userId(), j.getRequestedByUserId())) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the job owner or an administrator can stop the running scrape.");
                    }
                    runningJobId = j.getJobId();
                    break;
                }
            }
        }
        if (runningJobId != null) {
            cancelJob(actor, runningJobId);
            return true;
        }
        if (scraperService != null && scraperService.isJobRunning()) {
            if (!actor.isAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an administrator can stop maintenance jobs.");
            }
            scraperService.cancelJob();
            return true;
        }
        return false;
    }

    public void clearCoverageEnvelopes() {
        synchronized (queueLock) {
            if (coverageRepository != null) {
                coverageRepository.deleteAllInBatch();
            } else {
                fallbackCoverages.clear();
            }
        }
    }

    // ------------------------------------------------------------------ single-worker serial dispatcher

    private void dispatchLoop() {
        while (running) {
            ScrapeJobRequestEntity claimed = null;
            try {
                if (scraperService != null && scraperService.isJobRunning()) {
                    synchronized (signalLock) {
                        signalLock.wait(250L);
                    }
                    continue;
                }
                claimed = claimNextQueuedJob();
                if (claimed == null) {
                    synchronized (signalLock) {
                        if (running && peekQueuedJobCount() == 0) {
                            signalLock.wait(2000L);
                        }
                    }
                    continue;
                }

                notifyQueueListeners();
                executeClaimedJob(claimed);
                notifyQueueListeners();
            } catch (InterruptedException ie) {
                if (!running) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } catch (Throwable t) {
                log.error("ScrapeJobCoordinator dispatcher iteration error: {}", t.getMessage(), t);
                if (claimed != null) {
                    markJobFailed(claimed.getJobId(), t.getMessage());
                    notifyQueueListeners();
                }
            }
        }
    }

    private ScrapeJobRequestEntity claimNextQueuedJob() {
        synchronized (queueLock) {
            Optional<ScrapeJobRequestEntity> nextOpt = jobRepository != null
                ? jobRepository.findFirstByStatusOrderByCreatedAtAscJobIdAsc(ScrapeJobRequestEntity.STATUS_QUEUED)
                : fallbackJobs.stream()
                    .filter(j -> ScrapeJobRequestEntity.STATUS_QUEUED.equals(j.getStatus()))
                    .min(Comparator.comparing(ScrapeJobRequestEntity::getCreatedAt).thenComparingLong(ScrapeJobRequestEntity::getJobId));
            if (nextOpt.isEmpty()) {
                return null;
            }
            ScrapeJobRequestEntity job = nextOpt.get();
            job.setStatus(ScrapeJobRequestEntity.STATUS_RUNNING);
            job.setStartedAt(Instant.now());
            return saveJobLocked(job);
        }
    }

    private void executeClaimedJob(ScrapeJobRequestEntity job) {
        List<String> types = fromJsonList(job.getPropertyTypesJson());
        RightmoveScraperService.ScrapeJobStatus status;
        if (scraperService == null) {
            status = null;
        } else {
            status = scraperService.runManagedScrapeSynchronously(
                job.getCenterLocation(),
                job.getRadiusMiles(),
                job.getPortalProvider(),
                types,
                job.getMaxPrice(),
                job.getMinBedrooms()
            );
        }

        Instant finishedAt = Instant.now();
        String finalState = (status != null && status.state() != null) ? status.state().toUpperCase(Locale.ROOT) : "COMPLETED";
        int newlyIndexed = status != null ? Math.max(0, status.newlyIndexedCount()) : 0;
        String summary = status != null ? truncate(status.statusMessage(), 490) : "Completed";

        synchronized (queueLock) {
            ScrapeJobRequestEntity fresh = findJobByIdLocked(job.getJobId());
            if (fresh == null) {
                return;
            }
            if ("CANCELLED".equals(finalState)) {
                fresh.setStatus(ScrapeJobRequestEntity.STATUS_CANCELLED);
                fresh.setFinishedAt(finishedAt);
                fresh.setNewlyIndexedCount(newlyIndexed);
                fresh.setResultSummary(summary);
                saveJobLocked(fresh);
            } else if ("FAILED".equals(finalState) || (status != null && !status.accepted())) {
                fresh.setStatus(ScrapeJobRequestEntity.STATUS_FAILED);
                fresh.setFinishedAt(finishedAt);
                fresh.setNewlyIndexedCount(newlyIndexed);
                fresh.setErrorMessage(truncate(summary, 990));
                saveJobLocked(fresh);
            } else {
                fresh.setStatus(ScrapeJobRequestEntity.STATUS_COMPLETED);
                fresh.setFinishedAt(finishedAt);
                fresh.setNewlyIndexedCount(newlyIndexed);
                fresh.setResultSummary(summary);
                saveJobLocked(fresh);
                recordCoverageEnvelopeLocked(fresh, finishedAt);
            }
        }
    }

    private void markJobFailed(Long jobId, String errorMsg) {
        synchronized (queueLock) {
            ScrapeJobRequestEntity job = findJobByIdLocked(jobId);
            if (job != null && ScrapeJobRequestEntity.STATUS_RUNNING.equals(job.getStatus())) {
                job.setStatus(ScrapeJobRequestEntity.STATUS_FAILED);
                job.setFinishedAt(Instant.now());
                job.setErrorMessage(truncate(errorMsg, 990));
                saveJobLocked(job);
            }
        }
    }

    // ------------------------------------------------------------------ coverage math & internal helpers

    public static double haversineMiles(double lat1, double lon1, double lat2, double lon2) {
        if (Double.compare(lat1, lat2) == 0 && Double.compare(lon1, lon2) == 0) {
            return 0.0;
        }
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return 3958.7613 * c;
    }

    static boolean isEnvelopeCovering(
            double reqLat,
            double reqLon,
            double reqRadius,
            String reqProvider,
            List<String> reqTypes,
            int reqMaxPrice,
            int reqMinBeds,
            double covLat,
            double covLon,
            double covRadius,
            String covProvider,
            List<String> covTypes,
            int covMaxPrice,
            int covMinBeds) {
        // 1. Geometric circle containment
        double dist = haversineMiles(reqLat, reqLon, covLat, covLon);
        if (dist + reqRadius > covRadius + RADIUS_TOLERANCE_MILES) {
            return false;
        }

        // 2. Provider superset
        String normCovProvider = normalizeProvider(covProvider);
        String normReqProvider = normalizeProvider(reqProvider);
        if (!"all".equals(normCovProvider) && !normCovProvider.equals(normReqProvider)) {
            return false;
        }

        // 3. Property-type superset (empty or >= 5 normalized types means ALL types)
        Set<String> covTypeSet = new HashSet<>();
        if (covTypes != null) {
            for (String t : covTypes) {
                if (t != null && !t.isBlank()) {
                    covTypeSet.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        Set<String> reqTypeSet = new HashSet<>();
        if (reqTypes != null) {
            for (String t : reqTypes) {
                if (t != null && !t.isBlank()) {
                    reqTypeSet.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        boolean covIsAll = covTypeSet.isEmpty() || covTypeSet.size() >= ALL_VALID_TYPES_LOWER.size();
        boolean reqIsAll = reqTypeSet.isEmpty() || reqTypeSet.size() >= ALL_VALID_TYPES_LOWER.size();
        if (!covIsAll) {
            if (reqIsAll || !covTypeSet.containsAll(reqTypeSet)) {
                return false;
            }
        }

        // 4. Price ceiling superset (0 means uncapped)
        if (covMaxPrice > 0 && (reqMaxPrice <= 0 || covMaxPrice < reqMaxPrice)) {
            return false;
        }

        // 5. Bedroom floor superset (0 means any)
        if (covMinBeds > reqMinBeds) {
            return false;
        }
        return true;
    }

    private CoverageCheckResult checkCoverageLocked(
            CurrentUser actor,
            String center,
            double reqLat,
            double reqLon,
            double reqRadius,
            String reqProvider,
            List<String> reqTypes,
            int reqMaxPrice,
            int reqMinBeds) {
        boolean exceedsLimit = !actor.isAdmin() && reqRadius > USER_MAX_RADIUS_MILES;

        // First check queued or running jobs so concurrent duplicate/subset work is avoided
        for (ScrapeJobRequestEntity job : loadActiveJobsLocked()) {
            double covLat = job.getCenterLat() != null ? job.getCenterLat() : resolveCoordinates(job.getCenterLocation())[0];
            double covLon = job.getCenterLon() != null ? job.getCenterLon() : resolveCoordinates(job.getCenterLocation())[1];
            List<String> covTypes = fromJsonList(job.getPropertyTypesJson());
            if (isEnvelopeCovering(
                reqLat, reqLon, reqRadius, reqProvider, reqTypes, reqMaxPrice, reqMinBeds,
                covLat, covLon, job.getRadiusMiles(), job.getPortalProvider(), covTypes, job.getMaxPrice(), job.getMinBedrooms()
            )) {
                String label = (ScrapeJobRequestEntity.STATUS_RUNNING.equals(job.getStatus()) ? "Active job #" : "Queued job #")
                    + job.getJobId() + " (" + job.getCenterLocation() + " " + formatMiles(job.getRadiusMiles()) + " mi)";
                return new CoverageCheckResult(true, job.getCreatedAt(), label, job.getJobId(), USER_MAX_RADIUS_MILES, exceedsLimit);
            }
        }

        // Next check recent persisted coverage envelopes within freshness TTL
        Instant cutoff = Instant.now().minus(Duration.ofHours(coverageFreshnessHours));
        List<ScrapeCoverageEnvelopeEntity> recent = coverageRepository != null
            ? coverageRepository.findByCoveredAtAfterOrderByCoveredAtDesc(cutoff)
            : fallbackCoverages.stream()
                .filter(c -> c.getCoveredAt().isAfter(cutoff))
                .sorted(Comparator.comparing(ScrapeCoverageEnvelopeEntity::getCoveredAt).reversed())
                .toList();

        for (ScrapeCoverageEnvelopeEntity env : recent) {
            List<String> covTypes = fromJsonList(env.getPropertyTypesJson());
            if (isEnvelopeCovering(
                reqLat, reqLon, reqRadius, reqProvider, reqTypes, reqMaxPrice, reqMinBeds,
                env.getCenterLat(), env.getCenterLon(), env.getRadiusMiles(), env.getPortalProvider(), covTypes, env.getMaxPrice(), env.getMinBedrooms()
            )) {
                String label = "Covered sweep: " + env.getCenterLocation() + " (" + formatMiles(env.getRadiusMiles()) + " mi)";
                return new CoverageCheckResult(true, env.getCoveredAt(), label, null, USER_MAX_RADIUS_MILES, exceedsLimit);
            }
        }

        return new CoverageCheckResult(false, null, null, null, USER_MAX_RADIUS_MILES, exceedsLimit);
    }

    private ScrapeJobRequestEntity enqueueEntityLocked(
            String userId,
            boolean bypassUserLimit,
            String source,
            String center,
            double lat,
            double lon,
            double radius,
            String provider,
            List<String> types,
            int maxPrice,
            int minBedrooms) {
        ScrapeJobRequestEntity e = new ScrapeJobRequestEntity();
        e.setRequestedByUserId(userId);
        e.setStatus(ScrapeJobRequestEntity.STATUS_QUEUED);
        e.setBypassUserLimit(bypassUserLimit);
        e.setCenterLocation(center);
        e.setCenterLat(lat);
        e.setCenterLon(lon);
        e.setRadiusMiles(radius);
        e.setPortalProvider(provider);
        e.setPropertyTypesJson(toJson(types));
        e.setMaxPrice(maxPrice);
        e.setMinBedrooms(minBedrooms);
        e.setSource(source);
        e.setCreatedAt(Instant.now());
        if (jobRepository != null) {
            return jobRepository.save(e);
        }
        e.setJobId(fallbackJobIdSeq.getAndIncrement());
        fallbackJobs.add(e);
        return e;
    }

    private void recordCoverageEnvelopeLocked(ScrapeJobRequestEntity job, Instant coveredAt) {
        ScrapeCoverageEnvelopeEntity env = new ScrapeCoverageEnvelopeEntity();
        env.setCenterLocation(job.getCenterLocation());
        double[] coords = (job.getCenterLat() != null && job.getCenterLon() != null)
            ? new double[]{job.getCenterLat(), job.getCenterLon()}
            : resolveCoordinates(job.getCenterLocation());
        env.setCenterLat(coords[0]);
        env.setCenterLon(coords[1]);
        env.setRadiusMiles(job.getRadiusMiles());
        env.setPortalProvider(job.getPortalProvider());
        env.setPropertyTypesJson(job.getPropertyTypesJson());
        env.setMaxPrice(job.getMaxPrice());
        env.setMinBedrooms(job.getMinBedrooms());
        env.setCoveredAt(coveredAt);
        if (coverageRepository != null) {
            coverageRepository.save(env);
        } else {
            env.setCoverageId(fallbackCoverageIdSeq.getAndIncrement());
            fallbackCoverages.add(env);
        }
    }

    private ScrapeJobsSnapshot buildSnapshotLocked(CurrentUser viewer) {
        List<ScrapeJobRequestEntity> activeList = loadActiveJobsLocked();
        AnonymizedJobView activeView = null;
        List<AnonymizedJobView> queuedViews = new ArrayList<>();
        AnonymizedJobView myJob = null;

        int pos = 1;
        for (ScrapeJobRequestEntity j : activeList) {
            if (ScrapeJobRequestEntity.STATUS_RUNNING.equals(j.getStatus()) && activeView == null) {
                activeView = toAnonymizedView(j, viewer, 0);
                if (activeView.isMine() && myJob == null) {
                    myJob = activeView;
                }
            } else {
                AnonymizedJobView qv = toAnonymizedView(j, viewer, pos++);
                queuedViews.add(qv);
                if (qv.isMine() && myJob == null) {
                    myJob = qv;
                }
            }
        }

        List<ScrapeJobRequestEntity> recent = loadRecentCompletedLocked();
        List<AnonymizedJobView> recentViews = new ArrayList<>(recent.size());
        for (ScrapeJobRequestEntity r : recent) {
            recentViews.add(toAnonymizedView(r, viewer, 0));
        }

        return new ScrapeJobsSnapshot(activeView, queuedViews, queuedViews.size(), myJob, recentViews);
    }

    private AnonymizedJobView toAnonymizedView(ScrapeJobRequestEntity j, CurrentUser viewer, int queuePosition) {
        boolean isMine = viewer != null && Objects.equals(viewer.userId(), j.getRequestedByUserId());
        String ownerLabel;
        if (ScrapeJobRequestEntity.SOURCE_DAILY_SCHEDULE.equals(j.getSource())) {
            ownerLabel = isMine ? "Scheduled (Yours)" : "Daily Schedule";
        } else {
            ownerLabel = isMine ? "You" : "Another user";
        }
        return new AnonymizedJobView(
            j.getJobId(),
            j.getStatus(),
            j.getCenterLocation(),
            j.getRadiusMiles(),
            j.getPortalProvider(),
            ownerLabel,
            isMine,
            j.getSource(),
            queuePosition,
            j.getCreatedAt(),
            j.getStartedAt(),
            j.getFinishedAt(),
            j.getNewlyIndexedCount(),
            j.getResultSummary()
        );
    }

    private boolean hasActiveUserLimitedJob(String userId) {
        if (jobRepository != null) {
            return jobRepository.existsByRequestedByUserIdAndStatusInAndBypassUserLimitFalse(userId, ACTIVE_STATUSES);
        }
        return fallbackJobs.stream()
            .anyMatch(j -> Objects.equals(userId, j.getRequestedByUserId())
                && ACTIVE_STATUSES.contains(j.getStatus())
                && !j.isBypassUserLimit());
    }

    private List<ScrapeJobRequestEntity> loadActiveJobsLocked() {
        if (jobRepository != null) {
            return jobRepository.findByStatusInOrderByCreatedAtAscJobIdAsc(ACTIVE_STATUSES);
        }
        return fallbackJobs.stream()
            .filter(j -> ACTIVE_STATUSES.contains(j.getStatus()))
            .sorted(Comparator.comparing(ScrapeJobRequestEntity::getCreatedAt).thenComparingLong(ScrapeJobRequestEntity::getJobId))
            .toList();
    }

    private List<ScrapeJobRequestEntity> loadRecentCompletedLocked() {
        if (jobRepository != null) {
            return jobRepository.findTop10ByStatusInOrderByFinishedAtDescJobIdDesc(TERMINAL_STATUSES);
        }
        return fallbackJobs.stream()
            .filter(j -> TERMINAL_STATUSES.contains(j.getStatus()))
            .sorted(Comparator.comparing(ScrapeJobRequestEntity::getFinishedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingLong(ScrapeJobRequestEntity::getJobId).reversed())
            .limit(10)
            .toList();
    }

    private int peekQueuedJobCount() {
        synchronized (queueLock) {
            int count = 0;
            for (ScrapeJobRequestEntity j : loadActiveJobsLocked()) {
                if (ScrapeJobRequestEntity.STATUS_QUEUED.equals(j.getStatus())) {
                    count++;
                }
            }
            return count;
        }
    }

    private ScrapeJobRequestEntity findJobByIdLocked(Long jobId) {
        if (jobId == null) return null;
        if (jobRepository != null) {
            return jobRepository.findById(jobId).orElse(null);
        }
        return fallbackJobs.stream().filter(j -> Objects.equals(jobId, j.getJobId())).findFirst().orElse(null);
    }

    private ScrapeJobRequestEntity saveJobLocked(ScrapeJobRequestEntity entity) {
        if (jobRepository != null) {
            return jobRepository.save(entity);
        }
        return entity;
    }

    private double[] resolveCoordinates(String centerLocation) {
        if (stationService != null) {
            double[] resolved = stationService.resolveCenterCoordinates(centerLocation);
            if (resolved != null && resolved.length >= 2) {
                return resolved;
            }
        }
        return new double[]{GLASGOW_CENTRAL_LAT, GLASGOW_CENTRAL_LON};
    }

    private static int findPositionInSnapshot(ScrapeJobsSnapshot snap, Long jobId) {
        if (snap == null || jobId == null) return 0;
        if (snap.activeJob() != null && Objects.equals(snap.activeJob().jobId(), jobId)) {
            return 0;
        }
        if (snap.queuedJobs() != null) {
            for (AnonymizedJobView q : snap.queuedJobs()) {
                if (Objects.equals(q.jobId(), jobId)) {
                    return q.queuePosition();
                }
            }
        }
        return 0;
    }

    private static String normalizeCenter(String center) {
        if (center == null || center.isBlank()) return "Glasgow Central";
        String trimmed = center.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    private static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) return "rightmove";
        String p = provider.trim().toLowerCase(Locale.ROOT);
        return ("all".equals(p) || "rightmove".equals(p) || "onthemarket".equals(p)) ? p : "rightmove";
    }

    private static List<String> normalizePropertyTypes(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        return input.stream()
            .filter(Objects::nonNull)
            .map(String::trim)
            .filter(s -> ALL_VALID_TYPES_LOWER.contains(s.toLowerCase(Locale.ROOT)))
            .distinct()
            .toList();
    }

    private List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            return parsed != null ? parsed : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(List<String> list) {
        try {
            return objectMapper.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String formatMiles(double miles) {
        return Math.abs(miles - Math.rint(miles)) < 0.05
            ? String.format(Locale.ROOT, "%.0f", miles)
            : String.format(Locale.ROOT, "%.1f", miles);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }
}
