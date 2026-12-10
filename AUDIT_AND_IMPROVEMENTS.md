# Deep-Dive Audit & Improvement Backlog

- **Date:** `2026-12-08`
- **Baseline Commit:** `ea522b0` (`mvn test`: `183/183` passing, 0 skipped)
- **Scope:** Read-only full-codebase audit across Security/RBAC, Multi-User Concurrency & Scheduling, ScotRail NTROD Compiler & Commute Engine, Frontend/Admin Console UX & PWA WebAPK, OpenAI-Spec Cloud AI Client & Embeddings, and AWS Free Tier Readiness.

---

## Summary by Priority & Execution Batch

| Batch | Domain | P0 | P1 | P2 | Total |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **Batch A** | Security, RBAC & Multi-User Concurrency Hardening | 4 | 2 | 4 | 10 |
| **Batch B** | ScotRail NTROD Compiler, Router & Commute Consistency | 3 | 1 | 6 | 10 |
| **Batch C** | Frontend/Admin Console UX Fixes & PWA WebAPK Installability | 2 | 7 | 1 | 10 |
| **Batch D** | Cloud AI Client (Bedrock/Gemini/OpenAI), Embeddings & AWS Readiness | 3 | 8 | 1 | 12 |
| **Total** | | **12** | **18** | **12** | **42** |

---

## Execution Batches Overview

### Batch A — Security, RBAC & Multi-User Concurrency Hardening
- [ ] `[P0]` Block implicit `pg_catalog` system views (`pg_stat_activity`, `pg_settings`, `pg_roles`) in `ReadOnlySqlExecutor` (`run_sql` chat tool)
- [ ] `[P0]` Remove hardcoded default admin password (`N011KNWS`), reject blank passwords, add login/Basic-Auth rate limiting, and fix timing/length leaks
- [ ] `[P0]` Fix `CloudflareAccessAuthFilter` loopback bypass vs. `server.forward-headers-strategy: native`, `LocalRequestGuardFilter` `Origin` vs. `X-Forwarded-Host` mismatch, and wildcard `*.ts.net`
- [ ] `[P0]` Add DNS-resolved IP & domain SSRF checks for HTTPS redirects and fix bracketed `[::1]` loopback matching in `NetworkRailFeedSyncService`
- [ ] `[P1]` Fix `ScrapeJobCoordinator` TOCTOU lock contention permanently failing queued jobs during maintenance
- [ ] `[P1]` Fix `ScrapeJobCoordinator` cancellation races (lost startup cancels & User A cancelling User B's job)
- [ ] `[P2]` Tighten Controller RBAC, rate-limits, per-user SSE caps, and fail-closed `RequestUserContext`
- [ ] `[P2]` Fix local session eviction (`activeSessions.clear()`), login session rotation, raw `X-Forwarded-Proto` trust, and CSP/HSTS headers
- [ ] `[P2]` Eliminate SSE queue broadcast `2 × N` DB query storm, fix inverted fallback sort, and clean up dead/ignored fields
- [ ] `[P2]` Fix `DailyScheduleConsolidator`, `PropertyDailyFetchScheduler`, and `UserScrapeScheduleService` multi-user scheduling bugs

### Batch B — ScotRail NTROD Compiler, Router & Commute Consistency
- [ ] `[P0]` Fix NTROD STP `"C"` cancellation record ingestion (7,098 dropped), shortened `"O"` overlays (`< 2` stops), and same-STP tie-breaking
- [ ] `[P0]` Unify DB commute calculation across Admin recalculation, startup upgrade, and ingestion (end restart ping-pong, fix missing Clyde crossing penalty, add `runningLock` & batching)
- [ ] `[P0]` Add `Edinburgh` & `Falkirk High`/`Grahamston` coordinates in `glasgow-transit-network.json` and fix intercity routing
- [ ] `[P1]` Eliminate remaining static JSON bypasses in Train+Subway (`Partick`), grounded commute dossiers, and `reloadScotRailTimetable()` registry refresh
- [ ] `[P2]` Fix midnight `23:59 -> 00:01` wrap-around dropping onward legs in `ScotRailScheduleImporter` (14 real cases)
- [ ] `[P2]` Enforce pickup-only vs. set-down-only stop restrictions (36 tracked intermediate stops)
- [ ] `[P2]` Penalize evening/late-night-only direct trains (`peakTph == 0 && daytimeTph == 0`) instead of fabricating `1/hr peak` (29 pairs)
- [ ] `[P2]` Add `footpath`-only and `footpath + train` candidate branches to resolve 184 unreachable hub-origin pairs and improve `GLC -> EDB`
- [ ] `[P2]` Include frequency-aware onward wait time and `transferWalkMins` in cross-station interchange (`3b`)
- [ ] `[P2]` Add Windows NTFS `AccessDeniedException` retry in `atomicReplace` and use half-open `[420, 570)` / `[390, 1200)` intervals

### Batch C — Frontend/Admin Console UX Fixes & PWA WebAPK Installability
- [ ] `[P0]` Add raster PNG icons (`192x192`, `512x512`, `maskable`, iOS `180x180`) for Android WebAPK and iOS Home Screen installability
- [ ] `[P0]` Add `crossorigin="use-credentials"` to `<link rel="manifest">` so Cloudflare Access permits PWA manifest loading
- [ ] `[P1]` Add auth-safe Service Worker (`/sw.js`), `/offline.html`, and manifest `id`/`scope` identity fields
- [ ] `[P1]` Add Close button and `Escape` key handling to Live Server Log Drawer
- [ ] `[P1]` Clear private state on `logoutLocal()`, fix `z-[70]` modal stacking above login overlay, and lock scroll when `authRequired`
- [ ] `[P1]` Add global HTTP `401` expiry detection to stop infinite SSE reconnect loops and stop `initApp()` from swallowing `getAuthStatus()` errors
- [ ] `[P1]` Fix Admin Console polling timer leak on close and handle HTTP `409` conflict in `recompileLocalRailFeed()`
- [ ] `[P1]` Route Admin Console Section 2 feedback to `adminActionStatus` instead of hidden sidebar `scrapeStatus`
- [ ] `[P1]` Stop SSE `status` handler from flooding `/api/properties/scrape/jobs` on every progress tick
- [ ] `[P2]` Deduplicate admin controls, fix `isMyJobRunning()` scope checks, user-scoped `localStorage`, `pageshow` auth guard, toast timer leaks, dead `mobileToolsOpen`, iOS `input[type="password"]` zoom, and mobile Compare/Toast overlap

### Batch D — Cloud AI Client (Bedrock/Gemini/OpenAI), Embeddings & AWS Free Tier Readiness
- [ ] `[P0]` Make `spring.docker.compose.enabled` env-overridable and add `application-aws.yml` production profile
- [ ] `[P0]` Bound Headless Chrome RSS memory (`persistent-cdp`, `-Xmx`, swap) and `/dev/shm` usage for 1 GB AWS Free Tier instances
- [ ] `[P0]` Add `spring-boot-starter-actuator` (`/actuator/health`), exempt it from auth filters, and enable `server.shutdown: graceful`
- [ ] `[P1]` Auto-disable `chat_template_kwargs` when `chat-provider` is `openai`, `gemini`, or `bedrock`
- [ ] `[P1]` Gate `stream_options: { include_usage: true }` or retry once without it on HTTP `400`
- [ ] `[P1]` Fix `response_format` schema union/strictness fallbacks, omit redundant `tool_choice: "auto"`, and fix non-streaming multi-tool `call_0` ID bug
- [ ] `[P1]` Add HTTP `429` retry with `Retry-After` + exponential backoff and pre-stream retries in `postChatStream`
- [ ] `[P1]` Split `isModelInstalled` into chat-scoped and embedding-scoped checks for mixed-provider setups
- [ ] `[P1]` Skip paid cloud warmups on startup, normalize model IDs in model selection, expand vision family matching, and fix non-chat filtering
- [ ] `[P1]` Track `embedding_model` staleness via Flyway, log query dimension mismatches, auto-default 768 dims on cloud providers, and replace `embedLocks` with striped locks
- [ ] `[P1]` Cap/evict downloaded property media disk usage and externalize `./data/` and `./logs/` paths (`logging.file.name`)
- [ ] `[P2]` Make HikariCP pool size configurable for RDS `db.t4g.micro`, document RDS `sslmode=require` & Java 25 `--enable-native-access=ALL-UNNAMED`, and implement Bedrock/Gemini → local `llama-server` budget-guarded fallback

---

## Detailed Findings

### Batch A — Security, RBAC & Multi-User Concurrency Hardening

#### `[P0]` Implicit `pg_catalog` bypass in `run_sql` chat tool
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ReadOnlySqlExecutor.java:38-64, 237-242`
  - `src/main/java/com/glasgow/propertyagent/service/ai/ChatAssistantService.java:775`
- **Issue:** `RESTRICTED_TABLE_PATTERN` blocks the literal token `pg_catalog`, but PostgreSQL implicitly includes `pg_catalog` in `search_path`. Queries such as `SELECT query, usename FROM pg_stat_activity`, `SELECT name, setting FROM pg_settings`, or `SELECT * FROM pg_roles` do not contain `pg_catalog` and pass `FORBIDDEN` + `RESTRICTED_TABLE_PATTERN`. Any standard `USER` can prompt the chat assistant to inspect live SQL queries from other users (including private `user_property_comments`, `user_property_state`, `app_users`) or DB configuration.
- **Fix:** Block `\bpg_[a-z0-9_]+\b` and `\bcurrent_setting\b` in `ReadOnlySqlExecutor`, or switch from a denylist to an explicit table allowlist (`indexed_properties`, `property_embeddings`, `property_price_history`).

#### `[P0]` Hardcoded default local admin password, blank-password acceptance & missing brute-force protection
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/security/LocalSessionAuthService.java:37-63, 113-135`
  - `src/main/java/com/glasgow/propertyagent/controller/LocalAuthController.java:57-85`
  - `src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java:76`
  - `src/main/resources/application.yml:3, 110, 119-122`
- **Issue:**
  1. Local admin credentials default to `admin` / `N011KNWS` in both `@Value` fallbacks and `application.yml` while `server.address` defaults to `0.0.0.0` (`application.yml:3`) with `allow-lan-access: true` (`application.yml:110`). Anyone on the LAN (or with repo access when Cloudflare Access is off) gets `ROLE_ADMIN`. If `LOCAL_ADMIN_PASSWORD` is explicitly set to `""`, `expectedPasswordBytes` becomes empty (`LocalSessionAuthService.java:42`), allowing login with a blank password.
  2. Neither `POST /api/auth/login` nor `isValidBasicAuth` has per-IP rate limiting, exponential backoff, or lockout. Because `CloudflareAccessAuthFilter` checks `localAuthService.isAuthenticatedRequest(request)` (including Basic Auth) on every request, unlimited credential guessing works against any endpoint.
  3. `isValidBasicAuth` (`LocalSessionAuthService.java:130-131`) uses short-circuit `&&` between username and password checks, leaking username validity via timing, and passes raw UTF-8 bytes directly to `MessageDigest.isEqual`, which returns early on length mismatch.
- **Fix:** Remove the hardcoded password fallback; when `local-auth.enabled=true` and password is blank, fail startup or generate and log a one-time random bootstrap secret (or require a bcrypt/PBKDF2 hash). Add bounded per-IP failed-attempt throttling (`429`) across `/api/auth/login` and Basic Auth, and compare fixed-length SHA-256/HMAC digests without short-circuiting.

#### `[P0]` Loopback bypass vs. `server.forward-headers-strategy: native`, `LocalRequestGuardFilter` proxy `Origin` mismatch & wildcard `*.ts.net`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java:104-108, 129-147`
  - `src/main/java/com/glasgow/propertyagent/config/LocalRequestGuardFilter.java:33-35, 67-123`
  - `src/main/resources/application.yml:4, 110, 115`
- **Issue:**
  1. `application.yml:4` enables `server.forward-headers-strategy: native` (Tomcat `RemoteIpValve`). For proxies matching Tomcat's default `internalProxies` (`127.0.0.1`, RFC1918), `RemoteIpValve` strips `X-Forwarded-For` and rewrites `request.getRemoteAddr()`. If a local/internal proxy without `CF-Connecting-IP` forwards `X-Forwarded-For: 127.0.0.1`, `isDirectLoopback` sees no `X-Forwarded-For` and `remoteAddr == 127.0.0.1`, granting `CurrentUser.localAdmin()` when `allow-local-bypass=true`.
  2. `LocalRequestGuardFilter.isAllowedOriginForRequest` (`lines 96-112`) compares `Origin` host only against `Host` (`rawHostHeader`), ignoring `X-Forwarded-Host`. If `cloudflared` or Nginx rewrites `Host: 127.0.0.1:8080` while browser `Origin` is `https://homes.jebilkuruvila.online`, every `POST`/`PUT`/`DELETE` request is rejected with `403` even when the hostname is in `ALLOWED_HOSTS`.
  3. With `allow-lan-access: true`, `LOCAL_OR_TS_HOSTNAME` (`lines 33-35`) accepts **any** `*.ts.net` or `*.local` hostname (shared across all Tailscale tailnets), weakening DNS-rebinding protection if local auth is disabled.
- **Fix:** Default `allow-local-bypass` to `false` when `cloudflare-access.enabled=true` (and guard/restrict `internalProxies`). In `LocalRequestGuardFilter`, resolve effective host using `X-Forwarded-Host` (or permit `originHost` when in `extraAllowedHosts` behind a loopback proxy), and restrict `*.ts.net` to a configured tailnet suffix.

#### `[P0]` SSRF on HTTPS redirects & bracketed `[::1]` miss in Network Rail downloader
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/NetworkRailFeedSyncService.java:396-428`
- **Issue:** `validateRedirectUri` unconditionally allows any `https://` redirect (`lines 398-400`) without a host allowlist or resolved-IP check against loopback, RFC1918 private, link-local (`169.254.0.0/16` AWS IMDS, `fe80::/10`), IPv6 ULA (`fc00::/7`), or CGNAT (`100.64.0.0/10`) ranges. Additionally, `isLoopbackHost` (`line 420`) checks `"::1".equals(host)`, missing bracketed `"[::1]"` returned by `URI.getHost()`.
- **Fix:** Resolve all IPs via `InetAddress.getAllByName(stripBrackets(host))` for every non-loopback-test redirect, reject private/loopback/link-local/ULA/multicast/any-local addresses, and restrict redirects to expected Network Rail / S3 hosts (`*.networkrail.co.uk`, `*.amazonaws.com`).

#### `[P1]` `ScrapeJobCoordinator` TOCTOU lock race permanently fails queued jobs during maintenance
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/scraping/ScrapeJobCoordinator.java:507-524, 558-605`
- **Issue:** `dispatchLoop()` checks `!scraperService.isJobRunning()` (`line 507`), claims the next `QUEUED` job as `RUNNING` in PostgreSQL (`line 513`), and then invokes `scraperService.runManagedScrapeSynchronously(...)` (`line 564`), which acquires `stateTracker.tryAcquireJobLock()`. If a maintenance job (`startup-station-bus-upgrade`, `reconcile-metadata`, `embed-all`, `clear`, `reanalyze-llm`, `resume`) acquires the lock in between, `runManagedScrapeSynchronously` returns `accepted=false` and `executeClaimedJob` (`line 590`) **permanently marks the user's job `FAILED`** instead of returning it to `QUEUED`.
- **Fix:** When `status != null && !status.accepted()`, revert the job back to `STATUS_QUEUED` (`startedAt = null`) and pause before retrying instead of marking it `FAILED`.

#### `[P1]` `ScrapeJobCoordinator` cancellation races: dropped startup cancel & cancelling another user's job
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/scraping/ScrapeJobCoordinator.java:423-489, 523-525`
  - `src/main/java/com/glasgow/propertyagent/service/scraping/ScrapeJobStateTracker.java:299-322, 359-366`
- **Issue:**
  1. **Lost cancel on startup:** Between `claimNextQueuedJob()` setting DB `RUNNING` (`line 552`) and `executeClaimedJob` calling `stateTracker.beginScrapeJob(...)`, `cancelJob` sees `STATUS_RUNNING` and calls `scraperService.cancelJob()` (`line 454`). Either `stateTracker.cancelJob()` is a no-op (because `jobRunning` is still `false`), or `beginScrapeJob()` immediately overwrites `cancelRequested` back to `false` (`ScrapeJobStateTracker.java:360`).
  2. **Cancelling another user's job:** `cancelJob` releases `queueLock` at `line 451` and calls `scraperService.cancelJob()` outside the lock (`line 454`) with no job-ID check. If Job A completes right after releasing `queueLock` and User B's Job B starts, User A's cancel call kills User B's running scrape.
- **Fix:** Track the active `runningJobId` / `cancelRequestedJobId` atomically with `stateTracker` and `queueLock`, verify cancellation before entering `executeClaimedJob`, and enforce `expectedJobId` inside worker cancellation.

#### `[P2]` Controller RBAC, resource-exhaustion & information-disclosure gaps
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:663-671, 676-745, 781-826, 926-941, 1203-1226`
  - `src/main/java/com/glasgow/propertyagent/security/RequestUserContext.java:17-26`
- **Issue:**
  1. `POST /api/properties/{listingId}/commute-research` (`lines 926-941`) has no per-user or global rate/concurrency limit (unlike `ChatController`), allowing any `USER` to flood LLM and Overpass calls.
  2. `GET /api/properties/llm-status` (`lines 663-666`) passes `autoStartIfOffline=true`, allowing non-admin `USER`s to trigger OS process spawning (`ollama serve`) and read internal `baseUrl` / setup hints.
  3. `GET /api/properties/scrape-events` (`lines 676-734`) enforces a global `MAX_SSE_EMITTERS = 64` with no per-user cap (one `USER` can evict all other users' SSE streams), and `broadcastQueueSnapshot` (`line 742`) uses `getOrDefault(emitter, CurrentUser.localAdmin())`, failing open to admin if a concurrent removal race drops the map entry.
  4. `GET /api/properties/scrape/schedule` (`lines 1203-1226`) exposes `consolidatedSweeps` containing other users' exact `centerLocation`, `radiusMiles`, `maxPrice`, and `minBedrooms` to all `USER`s.
  5. `RequestUserContext.fromRequest` (`lines 17-26`) fails open to `CurrentUser.localAdmin()` whenever `ATTR_CURRENT_USER` is missing on a non-null `HttpServletRequest`.
- **Fix:** Add per-user rate limiting on `/commute-research`, restrict `autoStartIfOffline` and internal `baseUrl`/schedule sweeps to `ROLE_ADMIN`, add a per-user SSE connection cap, skip missing emitters in `broadcastQueueSnapshot`, and make `RequestUserContext` fail closed outside local/test mode.

#### `[P2]` Local session lifecycle, cookie rotation, raw `X-Forwarded-Proto` & CSP/HSTS headers
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/security/LocalSessionAuthService.java:65-73`
  - `src/main/java/com/glasgow/propertyagent/controller/LocalAuthController.java:57-109`
  - `src/main/java/com/glasgow/propertyagent/config/SecurityHeadersFilter.java:22-38`
- **Issue:**
  1. When `activeSessions.size() >= 128`, `LocalSessionAuthService.java:67` calls `activeSessions.clear()`, logging out **all** active sessions at once (trivial session-wipe DoS).
  2. `LocalAuthController.login` (`lines 57-85`) does not invalidate any pre-existing `PA_LOCAL_SESSION` cookie sent with the login request.
  3. `LocalAuthController.isHttps` (`lines 104-109`) trusts raw `X-Forwarded-Proto: https` even over untrusted HTTP; relying on `request.isSecure()` lets `server.forward-headers-strategy: native` handle trusted proxies cleanly.
  4. `SecurityHeadersFilter.java:26` allows `'unsafe-inline' 'unsafe-eval'` in `script-src` and omits `Strict-Transport-Security` on HTTPS responses.
- **Fix:** Evict only the oldest session at capacity, invalidate prior session tokens on login, use `request.isSecure()`, and add HSTS on HTTPS (plus tighten CSP once Alpine expressions don't require `unsafe-eval`).

#### `[P2]` SSE queue broadcast `2 × N` DB storm, inverted fallback sort & dead coordinator fields
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:736-774`
  - `src/main/java/com/glasgow/propertyagent/service/scraping/ScrapeJobCoordinator.java:248, 398, 712-715, 882-892, 921-929`
- **Issue:**
  1. `broadcastQueueSnapshot()` calls `scrapeJobCoordinator.getQueueSnapshotForUser(viewer)` per connected SSE emitter (`up to 64`), taking `queueLock` and running 2 DB queries per subscriber (`up to 128 queries` per queue event) on a single-threaded 200ms-timeout executor.
  2. `loadRecentCompletedLocked()` fallback (`ScrapeJobCoordinator.java:888-889`) appends `.reversed()` to the entire comparator chain, flipping `finishedAt` from descending to **ascending** (returning oldest 10 jobs with nulls first).
  3. `submitScrapeRequest` (`line 248`) ignores `boolean force`; `checkCoverage` (`line 398`) has a dead `exceedsLimit` variable; `resolveCoordinates` (`lines 921-929`) silently falls back to Glasgow Central coordinates on unknown place names.
- **Fix:** Fetch active/recent jobs once per broadcast and project `isMine`/`ownerLabel` per viewer in memory; fix the comparator direction; honor or remove `force`; surface unknown-location errors cleanly instead of defaulting to Glasgow Central.

#### `[P2]` Daily multi-user scheduler (`DailyScheduleConsolidator` / `PropertyDailyFetchScheduler` / `UserScrapeScheduleService`) bugs
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/schedule/DailyScheduleConsolidator.java:61, 102-141, 160-206`
  - `src/main/java/com/glasgow/propertyagent/service/schedule/PropertyDailyFetchScheduler.java:117, 228, 251-282`
  - `src/main/java/com/glasgow/propertyagent/service/schedule/UserScrapeScheduleService.java:140, 198-220`
  - `src/main/java/com/glasgow/propertyagent/entity/UserScrapeScheduleEntity.java`
- **Issue:**
  1. Unrecognized non-empty `propertyTypes` normalize to `List.of()`, which `widenPropertyTypes` (`line 163`) treats as **ALL 5** property types, accidentally widening the consolidated daily sweep to Flats/Terraced.
  2. `NaN` radius breaks `DailyScheduleConsolidator.consolidate` (`lines 105, 123, 129`) because `Double.compare(NaN, x) > 0` sorts `NaN` first and `Math.max(0.5, NaN)` stays `NaN`.
  3. Per-user `runHourUk` is saved (`UserScrapeScheduleService.java:140`) but never checked (`PropertyDailyFetchScheduler.java:117, 228`) — all users run on the global `4:00 AM` cron.
  4. `executeConsolidatedFetch` (`lines 251-282`) reads `listEnabledSchedules()` twice (TOCTOU between `previewConsolidatedSweeps()` and `line 255`), doesn't deduplicate queued `DAILY_SCHEDULE` jobs, and sets `awaitingJobOutcome = false` (`line 263`), leaving `lastStatus` stale.
  5. `UserScrapeScheduleService.syncOnWidenedScrape` (`lines 198-220`) shifts `centerLocation` to the new scrape point with `max(existingRadius, safeRadius)`, dropping coverage of the opposite side of the original saved circle; it also mutates disabled schedules without `@Version` optimistic locking.
- **Fix:** Validate/reject invalid `propertyTypes` and non-finite radii, capture a single schedule snapshot in `executeConsolidatedFetch`, guard duplicate `DAILY_SCHEDULE` enqueues, compute minimal enclosing circle on `syncOnWidenedScrape` only for enabled schedules, and either wire hourly per-user dispatch or remove unused `runHourUk`.

---

### Batch B — ScotRail NTROD Compiler, Router & Commute Consistency

#### `[P0]` 100% of real NTROD STP `"C"` cancellation records dropped + `"O"` overlay & tie-break bugs
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailScheduleImporter.java:211-229, 342-355`
- **Issue:** Lines 213–217 require `atoc_code == "SR"`, `applicable_timetable == "Y"`, and `CIF_train_category in {"OO","XX"}` *before* checking `CIF_stp_indicator`. Against `data/rail-schedule/toc-full.gz`, all **7,098** real STP `"C"` cancellation records omit `atoc_code` and `applicable_timetable` and carry `CIF_train_category: ""`, making `"C".equals(stp)` (`lines 227, 353, 366`) dead code (the existing unit test injected synthetic ATOC/category fields). Furthermore, `line 227` drops `"O"` overlays with `< 2` tracked stops instead of suppressing the underlying `"P"` schedule, and `line 349` uses strict `>` (`stpRank(s.stp()) > stpRank(existing.stp())`), letting earlier same-STP overlaps win over narrower/later dates.
- **Fix:** Inspect `CIF_stp_indicator` before ATOC/category filtering and retain `"C"` records (resolving cancellations only for known SR UIDs in `resolveActiveSchedulesForDate`). Keep `"O"` overlays even when `stops.size() < 2` (`line 240` already skips `< 2` stops post-resolution) and break same-STP ties by narrower date span, then later record.

#### `[P0]` DB commute ping-pong, Clyde crossing penalty mismatch, and unlocked N+1 recalculation
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/NetworkRailFeedSyncService.java:228-264`
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:306-340`
  - `src/main/java/com/glasgow/propertyagent/service/app/PropertyIngestionPipeline.java:1172-1188`
  - `src/main/java/com/glasgow/propertyagent/controller/AdminController.java:96-104`
  - `src/main/java/com/glasgow/propertyagent/service/app/StationCommuteService.java:1929-1944`
- **Issue:**
  1. `NetworkRailFeedSyncService:243-246` updates `fastestTrainMins` using NTROD `RoutedJourney::fastestTotalMins` (including Queen St → Central walk), while `PropertyAgentController:318,324,335` (startup upgrade) and `PropertyIngestionPipeline:1172` write static `glasgow-transit-network.json` `fastestTrainToGlasgowCentralMins` (79 direct stations differ). Every restart overwrites Admin recalculations back to static JSON.
  2. `NetworkRailFeedSyncService:242` uses `calculateDoorToCentralMins(dist, station)`, omitting River Clyde crossing penalties that startup upgrade and ingestion apply.
  3. `POST /api/admin/rail-schedule/recalculate-db` (`AdminController:99`) runs without acquiring `runningLock` (or scraper maintenance lock) and commits one `@Transactional` UPDATE per property row (`N+1` transactions).
- **Fix:** Centralize `resolveFastestCentralTrainMins(StationProfile)` and `calculateDoorToCentralMins(lat, lon, dist, station)` in `StationCommuteService` for all three call sites, guard recalculation with `runningLock`, and batch DB updates.

#### `[P0]` Missing coordinates & intercity routing for `"Edinburgh"` and `"Falkirk High"` / `"Falkirk Grahamston"`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/data/glasgow-transit-network.json` (`additionalLocations`)
  - `src/main/java/com/glasgow/propertyagent/service/app/StationCommuteService.java:1046-1049, 1388, 1405-1414`
- **Issue:** `"edinburgh"`, `"edinburgh waverley"`, `"falkirk high"`, and `"falkirk grahamston"` are missing from `additionalLocations`. As a result, `resolveCenterCoordinates("Edinburgh")` silently falls back to Glasgow Central coordinates (letting ~20m Bus/Subway to Central beat ~55m Train to `EDB`), and Falkirk targets are excluded from `targetIsIntercity` (`line 1388`), routing to Argyle Street instead of `FKK`/`FKG`.
- **Fix:** Add coordinates for Edinburgh / Edinburgh Waverley / Falkirk High / Falkirk Grahamston to `additionalLocations`, and resolve `routerTargetCrs` via `resolveTargetCrsSet(normTargetLower)` before falling back to `targetStation`.

#### `[P1]` Static `glasgow-transit-network.json` still bypasses `scotRailRouter` in Train+Subway, dossiers & UI endpoints
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/StationCommuteService.java:538-547, 711-713, 833, 1587-1627, 1997-2007`
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:616-641`
  - `src/main/java/com/glasgow/propertyagent/service/app/PropertyScoringEngine.java:338-339`
  - `src/main/resources/static/index.html:1064, 2001`
- **Issue:**
  1. `evaluateSubwayOption` (`lines 1587-1627`) uses static `typicalTrainToGlasgowCentralMins()` and `trainsPerHourPeak()`, and for `NORTH_CLYDE` stations transferring onto Subway at `Partick` (`line 1589`) it still charges the full train duration to **Glasgow Central** (+6–9 mins overstatement).
  2. `buildGroundedCommuteDossier` (`lines 1997-2007`) injects static `fastestTrainToGlasgowCentralMins()` even when routing to Edinburgh, Stirling, Partick, or Queen Street, feeding contradictory numbers to the LLM.
  3. `reloadScotRailTimetable()` never refreshes `stationRegistry` or `scotrailStationConfigs`, leaving `/stations`, `/transit-map-data`, `lookupStationDetails`, `buildNearbyFreeParkAndRideList`, and `RankedPropertyResponse.stationProfile` (`index.html:2001`) on static pre-NTROD figures.
- **Fix:** Route `evaluateSubwayOption` rail legs via `scotRailRouter` to the actual interchange CRS (`PTK` / `GLQ,GQL` / `GLC,GCL`), derive `fastestNote` from the actual routed journey to `targetLabel`, and overlay active `scotRailRouter` Central/Queen St metrics onto an immutable snapshot of `stationRegistry` / `scotrailStationConfigs` on startup and reload.

#### `[P2]` Midnight wrap-around at `23:59 -> 00:01` stops in `ScotRailScheduleImporter`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailScheduleImporter.java:386-403`
- **Issue:** Verified **14** occurrences in `toc-full.gz` (e.g., `Y53075` at `ARGYLST`: `public_arrival="2359"`, `public_departure="0001"`). Because `probe = rawArr` (`1439`), `dayOffset` stays `0`, so `dep = 1` (`00:01` same day) while `arr = 1439`, making the next stop (`00:04` -> `1444`) compute `dur = 1443 > 240` and drop all onward legs.
- **Fix:** Advance `dayOffset` independently for arrival (`rawArr` vs `prevRawMin`) and departure (`rawDep` vs `prevRawMin`).

#### `[P2]` Pickup-only & set-down-only stops treated as bidirectional
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailScheduleImporter.java:244-251`
- **Issue:** Verified **36** tracked intermediate stops in `toc-full.gz` (545 network-wide, e.g. `STG`, `UDD`, `DMR`) have only `public_arrival` (set-down only) or only `public_departure` (pickup only). Fallback `depMins -> arrMins` and `arrMins -> depMins` permits illegal boarding/alighting edges.
- **Fix:** Require `origin.depMins() >= 0` for origins (`i`) and `dest.arrMins() >= 0` for destinations (`j`).

#### `[P2]` Evening/late-night-only direct trains beat peak routes and fabricate `1/hr peak`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailJourneyRouter.java:260-281, 398-402`
- **Issue:** `effectiveTph(edge)` returns `Math.max(1, edge.daytimeTph())`, fabricating `1/hr peak` on 29 pairs with `peakTph == 0 && daytimeTph == 0` (e.g. `MTH -> HLY`, `CTE -> BRN`, `BGI -> WSH`) so late-night direct trains beat genuine `2/hr` peak 1-change connections.
- **Fix:** Add a heavy generalized-cost penalty (e.g. `+60m`) to edges with `peakTph == 0 && daytimeTph == 0` and avoid displaying `"1/hr peak"` when both are `0`.

#### `[P2]` 184 hub-origin pairs unreachable & `GLC -> EDB` suboptimal (missing `footpath + train`)
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailJourneyRouter.java:235-386`
- **Issue:** Across 22,650 pairs in `scotrail-timetable.json`, **184 pairs** originating at `GLC`, `GCL`, `GLQ`, or `GQL` return `Optional.empty()` (`GLC -> CRO/STG`, `GLQ -> EKL`, etc.) because `computeBestRoute` implements `train + footpath` and `train + footpath + train` but lacks `footpath + train` (and `footpath`-only `GLC -> GLQ`). Similarly `GLC -> EDB` routes via Shotts (84m) rather than 12m walk `GLC -> GLQ` + 48m express (60m, 4/hr).
- **Fix:** Add `footpath`-only and `footpath + train` candidate evaluation branches in `computeBestRoute`.

#### `[P2]` Cross-station interchange (`3b`) omits onward wait time & sets `transferWalkMins = 0`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailJourneyRouter.java:360-377`
- **Issue:** Unlike same-station transfer (`3a`, `line 328`), `3b` omits wait time for `leg2` frequency (letting a cross-station walk into a 1/hr train score cheaper than a same-station transfer into a 1/hr train) and hardcodes `transferWalkMins = 0` (`line 374`) despite appending a 5–15m `"WALK"` leg.
- **Fix:** Use `Math.max(fp.interchangeMins(), fp.walkMins() + wait(tph2))` and set `transferWalkMins = fp.walkMins()`.

#### `[P2]` Windows NTFS `AccessDeniedException` in `atomicReplace` & closed-interval frequency bounds
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/app/NetworkRailFeedSyncService.java:441-447`
  - `src/main/java/com/glasgow/propertyagent/service/app/ScotRailScheduleImporter.java:74-79`
- **Issue:** On Windows NTFS, `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)` throws `AccessDeniedException` (not `AtomicMoveNotSupportedException`) when briefly scanned/read concurrently. Separately, peak (`420..570`) and daytime (`390..1200`) checks are inclusive `<=` on both ends instead of half-open `[420, 570)` / `[390, 1200)`.
- **Fix:** Retry briefly and fall back to non-atomic `REPLACE_EXISTING` on `AccessDeniedException`, and use half-open `[start, end)` bounds in `PairAccumulator`.

---

### Batch C — Frontend/Admin Console UX Fixes & PWA WebAPK Installability

#### `[P0]` Missing raster PNG icons for Android WebAPK & iOS Home Screen
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/manifest.json:9-16`
  - `src/main/resources/static/index.html:12-13`
  - `src/main/resources/static/img/` (only `icon.svg` and `placeholder.svg` exist)
- **Issue:** Android Chrome WebAPK requires raster PNG/WebP icons (`192x192`, `512x512`, plus `purpose: "maskable"`), and iOS Safari ignores SVG in `apple-touch-icon` (requires `180x180` PNG). SVG-only manifests degrade to basic shortcuts instead of true app-drawer WebAPKs.
- **Fix:** Generate and register `/img/icon-192.png`, `/img/icon-512.png`, `/img/icon-maskable-512.png`, and `/img/apple-touch-icon.png` (`180x180`).

#### `[P0]` `<link rel="manifest">` missing `crossorigin="use-credentials"` behind Cloudflare Access
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/index.html:11`
  - `src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java:89-111`
- **Issue:** Browsers fetch `manifest.json` without cookies unless `crossorigin="use-credentials"` is set. Behind Cloudflare Access, credential-less manifest requests fail with 302/401, blocking PWA installation.
- **Fix:** Update `<link rel="manifest" href="/manifest.json" crossorigin="use-credentials">`.

#### `[P1]` Missing Service Worker (`/sw.js`), offline fallback & manifest `id`/`scope`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/manifest.json:1-17`
  - `src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java:164-177`
- **Issue:** No Service Worker is registered for app-shell caching or `/offline.html` handling, and `manifest.json` omits `"id": "/"` and `"scope": "/"` for stable WebAPK identity.
- **Fix:** Add an auth-safe `/sw.js` (caching static shell assets only, never `/api/*`, network-first navigations with `/offline.html` fallback), register `/sw.js` in `CloudflareAccessAuthFilter.isPublicLocalAuthPath`, and add `"id": "/"` / `"scope": "/"` to `manifest.json`.

#### `[P1]` Live Server Log Drawer has no Close button and ignores `Escape`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/index.html:216-219, 437-451`
  - `src/main/resources/static/js/app.js:228-238`
- **Issue:** Opening logs from Admin Console runs `closeAdminPage(); toggleLogs()`. The log drawer only renders a **Refresh Logs** button with no Close button, and `handleEscapeKey()` does not close `showLogs`.
- **Fix:** Add a Close button (`@click="showLogs = false"`) to the log drawer and handle `this.showLogs = false` in `handleEscapeKey()`.

#### `[P1]` `logoutLocal()` leaves private data visible, `z-[70]` modals stack above login & `authRequired` lacks scroll lock
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/index.html:42-79, 1711, 2124`
  - `src/main/resources/static/js/app.js:312-336, 410-418`
- **Issue:** `logoutLocal()` does not clear `results`, `selectedProperty`, `showAdminPage`, `showCompareModal`, `chatOpen`, `showLogs`, `logLines`, `toasts`, or `currentUser`. Login Overlay shares `z-[70]` with later DOM modals (which paint *over* the login prompt), and `syncModalUiState` does not lock scroll on `authRequired`.
- **Fix:** Reset sensitive state and open modals inside `logoutLocal()`, raise Login Overlay z-index/opacity (`z-[90]` or hide main workspace while `authRequired`), and include `authRequired` in `syncModalUiState`.

#### `[P1]` No global HTTP `401` expiry handler -> infinite SSE reconnect loop; `initApp()` swallows errors
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/js/api.js:5-16`
  - `src/main/resources/static/js/app.js:337-345, 978-1047`
  - `src/main/java/com/glasgow/propertyagent/security/LocalSessionAuthService.java:33`
- **Issue:** After server restart or 24h TTL expiry, `api.js:fetchJson()` does not trigger re-authentication on HTTP `401`, and `initSse()` retries `EventSource('/api/properties/scrape-events')` every 5s forever. Additionally `initApp()` swallows `Api.getAuthStatus()` errors and runs `bootstrapAuthenticatedApp()`.
- **Fix:** Dispatch a global auth-expired event on HTTP `401` (and when `EventSource` closes while authenticated, verify `/api/auth/status` before scheduling reconnects); avoid falling through `bootstrapAuthenticatedApp()` if `getAuthStatus()` fails.

#### `[P1]` Admin Console polling timer leak on close & `recompileLocalRailFeed()` HTTP `409` false success
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/js/app.js:2409-2498`
  - `src/main/resources/static/js/api.js:279-291`
- **Issue:** `loadAdminRailStatus()` does not re-check `this.showAdminPage` after `await` before scheduling `setTimeout(..., 2000)`, leaking timers after modal close. Meanwhile `recompileLocalRailFeed()` ignores `res._httpStatus === 409`, displaying a green success message on conflict.
- **Fix:** Guard timer scheduling on `this.showAdminPage && isPollingNeeded` before/after `await`, and check `res._httpStatus === 409` in `recompileLocalRailFeed()` matching `submitNetworkRailSync()`.

#### `[P1]` Admin Console Section 2 feedback hidden behind modal backdrop for 5 of 7 actions
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/index.html:187-235, 934`
  - `src/main/resources/static/js/app.js:794-817, 1307-1333, 1577-1652, 1832-1862`
- **Issue:** `reanalyzeLlm()`, `triggerEmbedAll()`, `resumeQueue()`, and `clearDatabase()` write status messages exclusively to sidebar `scrapeStatus` (hidden behind the Admin Console backdrop) rather than `adminActionStatus`.
- **Fix:** Mirror action status/error messages into `this.adminActionStatus` whenever `this.showAdminPage` is true (or unify a helper).

#### `[P1]` SSE `status` handler floods `/api/properties/scrape/jobs` on every progress tick
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/js/app.js:983-1028`
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:736-774`
- **Issue:** `es.addEventListener('status', ...)` calls `await this.loadScrapeJobs()` (`app.js:1008`) on *every* progress tick, even though queue updates already arrive on the `queue` SSE event (`app.js:1022`).
- **Fix:** Remove redundant `loadScrapeJobs()` from the `status` event listener (fetch only on `queue` changes or terminal transitions).

#### `[P2]` Duplicated admin controls, inconsistent `isMyJobRunning()` scope, unscoped `localStorage` & mobile/iOS polish
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/static/index.html:200-211, 230, 404-432, 562, 890, 983, 1013-1019, 2251-2255, 2356, 2370`
  - `src/main/resources/static/js/app.js:126, 240-292, 302-308, 359, 437, 512, 1416, 2160, 2197, 2402`
  - `src/main/resources/static/js/state.js:153-157`
- **Issues:**
  - `clearDatabase()`, `triggerEmbedAll()`, and `resumeQueue()` are duplicated between Admin Console and sidebar/header with mismatched progress/disable states.
  - Saved Stations (`index.html:562`, `app.js:512`), Sync Expanded Range (`:983`), `relaxSidebarFilters()` (`app.js:1416`), and `resetAllFilters()` (`:2160`) check global `scrapeJob.running` instead of `isMyJobRunning()`.
  - `loadPreferences()` (`app.js:437`) reads hard-coded `'glasgow_property_filters_v1'` instead of the user-scoped key (`state.js:153-157`), and `bootstrapAuthenticatedApp()` (`:359`) doesn't re-sync `offersOverSelectValue` / `showSecondCommuter`.
  - `pageshow` (`app.js:302-308`) triggers `loadScrapeStatus(true)` + `initSse()` even when `authRequired` is true; toast `setTimeout`s (`:2197`) aren't cleared in `cleanupResources()`; `mobileToolsOpen` (`:126`, `:2402`) is dead state.
  - `input[type="password"]` is omitted from the `@media (max-width: 639px)` 16px no-zoom CSS rule (`index.html:2255`), and `.ai-chat-compare-bar` overlaps `.ai-chat-toast-stack` at `bottom: calc(68px + env(safe-area-inset-bottom, 0px))` (`index.html:2251-2252, 2356, 2370`).
- **Fix:** Batch UI cleanup across `index.html` and `app.js` alongside verifying CSS tokens against `vendor/tailwind.min.css`.

---

### Batch D — Cloud AI Client (Bedrock/Gemini/OpenAI), Embeddings & AWS Free Tier Readiness

#### `[P0]` Hardcoded `spring.docker.compose.enabled: true` & missing `application-aws.yml` profile
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/application.yml:47-51`
  - `pom.xml:56-61`
- **Issue:** `spring.docker.compose.enabled: true` has no env var placeholder (`${SPRING_DOCKER_COMPOSE_ENABLED:true}`), and no `application-aws.yml` exists. Running on EC2 against RDS without an explicit env override attempts to start `compose.yaml`.
- **Fix:** Replace literal `true` with `${SPRING_DOCKER_COMPOSE_ENABLED:true}` and create `src/main/resources/application-aws.yml` tailored for RDS + Tailscale/Cloud AI + Cloudflare Tunnel.

#### `[P0]` Headless Chrome RSS RAM (`persistent-cdp: true`) & `/dev/shm` hazard on 1 GB Free Tier instances
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/scraping/HeadlessChromeService.java:58, 65-66, 127-162, 190-198, 746-755`
  - `src/main/resources/application.yml:91-96`
- **Issue:** `persistent-cdp: true` holds a warm `1920x1080` Chromium process for 5 minutes (300–600 MB RSS on top of JVM heap), risking OOM-killer termination on 1 GB Free Tier instances (`t2.micro`/`t3.micro`/`t4g.micro`). Also `shouldUseNoSandbox()` (`lines 156-162`) only adds `--disable-dev-shm-usage` inside Docker or as `root`, risking `/dev/shm` exhaustion on standard Linux EC2 users.
- **Fix:** Allow `persistent-cdp: false` / smaller viewport in `application-aws.yml`, always include `--disable-dev-shm-usage` on Linux, and document mandatory 2 GB EC2 swap + JVM `-Xmx` cap.

#### `[P0]` Missing Actuator `/actuator/health` endpoint & `server.shutdown: graceful`
- [ ] **Track & Fix**
- **Files:**
  - `pom.xml`
  - `src/main/resources/application.yml`
  - `src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java:149-178`
- **Issue:** No health probe endpoint exists (`/actuator/health` or `/healthz`) and `CloudflareAccessAuthFilter` rejects unauthenticated health probes with `401`. Also `server.shutdown: graceful` is unconfigured, risking abrupt `SIGTERM` drops during deployments.
- **Fix:** Add `spring-boot-starter-actuator` exposing `/actuator/health` (liveness/readiness), exempt `/actuator/health` in `CloudflareAccessAuthFilter` (read-only status only), and enable `server.shutdown: graceful` with `spring.lifecycle.timeout-per-shutdown-phase: 20s`.

#### `[P1]` `sendChatTemplateKwargs` defaults to `true` even for cloud providers (`openai`, `gemini`, `bedrock`)
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java:121, 700-703`
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaApiClient.java:126-148`
  - `src/main/resources/application.yml:66`
- **Issue:** `send-chat-template-kwargs` defaults to `true`. Every chat/vision/synthesis call injects `"chat_template_kwargs": {"enable_thinking": false}`, triggering immediate HTTP `400` rejections on strict cloud OpenAI endpoints unless manually overridden.
- **Fix:** Auto-disable `chat_template_kwargs` when `chat-provider` is `openai`, `gemini`, or `bedrock` (unless explicitly enabled).

#### `[P1]` Unconditional `stream_options: { include_usage: true }` with no HTTP `400` fallback
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java:382-417, 711-714`
- **Issue:** `buildOpenAiChatRequest` unconditionally emits `"stream_options": {"include_usage": true}` when streaming. Bedrock gateways and some Gemini versions reject unknown `stream_options` with HTTP `400`, failing `postChatStream` immediately.
- **Fix:** Make `stream_options` configurable (default off for `bedrock`) and retry once without `stream_options` on HTTP `400` rejection.

#### `[P1]` `response_format` (`json_schema` + union types), `tool_choice: "auto"` & non-streaming multi-tool `call_0` bug
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java:686-709, 747, 765, 813-816`
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaPromptTemplates.java:123-153`
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaAgentService.java:976-986, 1058-1095`
  - `src/main/java/com/glasgow/propertyagent/service/ai/ChatAssistantService.java:616-619`
- **Issue:**
  1. `metadataJsonSchema()` uses `"type": ["integer", "null"]` / `["string", "null"]` and omits `"additionalProperties": false`, causing Gemini/strict OpenAI/Bedrock schemas to return `400` and degrade synthesis to regex heuristics without falling back to `json_object` -> plain JSON.
  2. Sending `"tool_choice": "auto"` explicitly when `tools` are attached can trigger `400` errors on gateways with restricted `tool_choice` support, and `looksLikeToolsUnsupported` misses errors that omit the word `"tools"`.
  3. In non-streaming `normalizeOpenAiChatResponse` (`line 815`), missing `tool_calls[i].id` values are not synthesized (`"call_" + idx`), so round-2 tool messages (`line 747`) send `"call_0"` for every tool response while the assistant message emits `"call_0"`, `"call_1"`, causing HTTP `400`.
- **Fix:** Normalize union schemas / fall back `json_schema` → `json_object` → plain JSON on `400`, omit default `"tool_choice": "auto"`, and synthesize indexed `"call_" + idx` IDs in `normalizeOpenAiChatResponse`.

#### `[P1]` Missing HTTP `429` retry / `Retry-After` backoff & zero pre-stream retry on `postChatStream`
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java:382-450, 848-881`
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaApiClient.java:678-711`
- **Issue:** `isRetryable` only retries `502`/`503`/`504` once after a fixed 400ms delay (ignoring `429` throttling and `Retry-After`), and `postChatStream` performs zero retries.
- **Fix:** Include `429` and `408` in `isRetryable`, honor bounded `Retry-After` headers with exponential jittered backoff (2–3 attempts), and retry pre-stream errors in `postChatStream`.

#### `[P1]` `isModelInstalled` broken for mixed providers
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaApiClient.java:175-181, 285-301, 365-378`
  - `src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java:154-156`
- **Issue:** When `chatProvider=ollama` and `embeddingProvider=llamacpp` with `skipModelDiscovery=true`, `isModelInstalled(chatModel)` returns `true` even when Ollama is offline, because line 367 checks `(useLlamaCppForChat() || useLlamaCppForEmbeddings())`.
- **Fix:** Split into `isChatModelInstalled(String)` and `isEmbeddingModelInstalled(String)` and use `isEmbeddingModelInstalled` in `PropertyEmbeddingService.isModelOnline()`.

#### `[P1]` Cloud model discovery & billable startup warmups
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/OllamaAgentService.java:181-241, 280-396`
  - `src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java:639-651`
- **Issue:** Startup warmup sends billable chat + embed requests on Gemini/OpenAI whenever `skipModelDiscovery=false`. `findBestVisionModel` does not strip `models/` or recognize `gemini`/`nova`/`claude`/`gpt-4o`/`gpt-4.1`, and `findBestTextModel` can match non-chat models (`imagen-*`, `veo-*`, `tts-*`, `whisper-*`, `dall-e-*`) or substring-match `gemini-2.5-flash-preview-tts` before exact matches.
- **Fix:** Skip warmups on cloud providers (`gemini`, `bedrock`, `openai`), normalize model IDs in discovery, prioritize exact matches before substring matches, expand vision model patterns, and exclude audio/image/video generation IDs.

#### `[P1]` `PropertyEmbeddingService` dimension mismatches, missing `embedding_model` staleness tracking & `embedLocks` race
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java:31, 127-128, 193-197, 420-454, 586-587, 622-623, 699-708`
  - `src/main/resources/db/migration/V1__baseline_schema.sql:47-54`
  - `src/main/resources/db/migration/V4__batch3_pgvector_fts_and_indexes.sql:5-14`
  - `src/main/resources/application.yml:57-58, 67`
- **Issue:**
  1. `property_embeddings` lacks an `embedding_model` column: switching between two 768d models (`nomic-embed-text` -> `gemini-embedding-001` with `dimensions=768`) leaves old vectors marked non-stale, silently corrupting cosine similarity results.
  2. Cloud defaults (`gemini-embedding-001` 3072d, `text-embedding-3-small` 1536d, `titan-embed-text-v2` 1024d) mismatch `vector(768)` when `embedding-dimensions` is `0`, and query mismatches silently return empty results without logging.
  3. `embedLocks.remove(listingId, listingLock)` (`lines 430-454`) outside synchronization permits Thread C to allocate a new lock while Thread B waits on the old lock, allowing concurrent `DELETE`+`INSERT` races.
- **Fix:** Add Flyway migration for `embedding_model VARCHAR(128)`, mark mismatched-model rows stale in `embedAllProperties(false)`, auto-default `dimensions=768` for OpenAI/Gemini when unset, log query dimension mismatches loudly, and replace `embedLocks` with striped locks (`Object[256]`).

#### `[P1]` Unbounded local disk growth for scraped media & hardcoded relative `./data/` / `./logs/` paths
- [ ] **Track & Fix**
- **Files:**
  - `src/main/java/com/glasgow/propertyagent/service/scraping/PropertyMediaService.java:53-54, 173-248`
  - `src/main/java/com/glasgow/propertyagent/config/WebMvcConfig.java:16`
  - `src/main/java/com/glasgow/propertyagent/service/app/NetworkRailFeedSyncService.java:50, 95`
  - `src/main/java/com/glasgow/propertyagent/controller/PropertyAgentController.java:943`
  - `src/main/java/com/glasgow/propertyagent/service/ai/ChatAssistantService.java:85`
- **Issue:** Downloaded photos/floorplans (up to 10 MB/file) in `./data/property-images/` have no disk cap or cleanup TTL (risking 30 GB Free Tier EBS exhaustion), and `./data/...` / `logs/property-agent.log` are hardcoded instead of using config properties (`logging.file.name`).
- **Fix:** Add configurable storage root paths, read `${logging.file.name:logs/property-agent.log}` in log viewer services, and add a bounded disk quota / stale-listing image cleanup job.

#### `[P2]` HikariCP pool sizing, RDS TLS, Java 25 packaging & Bedrock → Local `llama-server` budget fallback
- [ ] **Track & Fix**
- **Files:**
  - `src/main/resources/application.yml:29-37`
  - `pom.xml:21, 114`
  - `AWS_HOSTING_AND_OPENAI_API_PLAN.md`
- **Issue & Roadmap:**
  1. Hardcoded `maximum-pool-size: 16` / `minimum-idle: 4` leaves tight headroom on RDS `db.t4g.micro` (~80–112 `max_connections`); make pool limits env-configurable (max `8–10` / min-idle `2`), configure `max-lifetime`/`keepalive-time`, and require `?sslmode=require` on RDS PG17.
  2. Deployment scripts/systemd units/Dockerfile must target JDK 25 with `--enable-native-access=ALL-UNNAMED` and bounded `-Xmx` heap flags.
  3. Implement the planned budget-guarded Cloud Primary (`Bedrock` / `Gemini`) → Home `llama-server` fallback (`V12__ai_usage_budget.sql`, cooldown circuit-breaker on quota/`429` exhaustion, plus configurable `llm-concurrency` workers) as outlined in `AWS_HOSTING_AND_OPENAI_API_PLAN.md`.
