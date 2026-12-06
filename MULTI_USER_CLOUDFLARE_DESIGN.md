# Multi-User & Cloudflare Tunnel Internet Exposure Design

> **Status:** Architecture & Implementation Blueprint (Design Draft)  
> **Target Repository:** `glasgow-property-ai-agent`  
> **Scope:** Public internet exposure via Cloudflare Tunnel + Multi-user isolation (shortlists, comments, saved target stations) + Serialized multi-user scrape job queue (`1 running globally`, `max 1 active/queued per user`).

---

## 1. Overview & Design Goals

Today, Glasgow Property AI Agent runs as a single-user local/LAN application on `:8080`:
- Zero application-level authentication (`pom.xml` has no Spring Security starter; all endpoints are open once past `LocalRequestGuardFilter`).
- Buyer workflow state (`user_property_state`) is keyed solely by `listing_id` (`V3__phase3_buyer_workflow_and_home_report.sql`), meaning every user shares one shortlist, hide list, viewing status, and `viewing_notes` text box.
- Target commute station (`centerLocation`), Partner B hub (`secondCenterLocation`), budget, and Must-Have criteria live only in browser `localStorage` (`static/js/state.js`), so preferences do not follow a user across devices or isolate between users.
- Background scrapes use a single global lock (`ScrapeJobStateTracker` in `RightmoveScraperService.java`), immediately rejecting any second request with `409 Conflict`.

### Target State
1. **Safe Internet Exposure via Cloudflare Tunnel (`cloudflared`):**
   - Cloudflare Zero Trust Access authenticates every user at the edge; Spring Boot cryptographically verifies `Cf-Access-Jwt-Assertion` at the origin (zero trust defense-in-depth).
   - App binds strictly to `127.0.0.1:8080` (`llama-server` on `127.0.0.1:8081` & `:8082` and PostgreSQL on `127.0.0.1:5432` are never exposed).
   - Security headers, private media caching, SSE keepalives, WAF rate limits, and chat SQL/SSRF tightening protect both host and user data.
2. **Multi-User Isolation Over a Shared Property Catalog:**
   - **Shared once, read by many:** Rightmove/OnTheMarket scraping, local photo downloads, Vision/LLM metadata, pgvector embeddings, and station/bus profiles remain shared across all users (`indexed_properties`, `property_embeddings`, `property_price_history`, `scrape_queue`).
   - **Private per user:** Identity & role (`app_users`), shortlist/hide/viewing status (`user_property_state`), timestamped comments (`user_property_comments`), saved target stations & preferences (`user_saved_stations`, `user_preferences`), and personal scrape job ownership (`scrape_job_requests`).
3. **Serialized Multi-User Scrape Job Queue:**
   - **1 running globally:** A single `ScrapeJobDispatcher` processes queued scrape jobs serially so the RTX 3050 4 GB GPU (`gemma4:e2b`) and home IP (Rightmove/OTM rate limits) are never overloaded.
   - **Max 1 active/queued per user:** Enforced atomically in PostgreSQL via a partial unique index (`WHERE status IN ('QUEUED', 'RUNNING')`).
4. **Seamless Local Development:**
   - Direct `localhost` / `127.0.0.1` traffic (when Cloudflare Access config is absent) resolves to a default local `ADMIN` user, with optional dev header override for multi-user testing.

---

## 2. End-to-End Architecture & Request Flow

```mermaid
flowchart LR
    U["Internet User (Browser / Phone)"] -->|"HTTPS + Zero Trust Login"| CF["Cloudflare Edge (WAF + Rate Limit + Access OTP/SSO)"]
    CF -->|"Signed Cf-Access-Jwt-Assertion"| CFD["cloudflared Daemon (Local PC)"]
    CFD -->|"HTTP 127.0.0.1:8080 (Real Public Host Header)"| SEC["SecurityHeadersFilter + LocalRequestGuardFilter"]
    SEC --> AUTH["CloudflareAccessAuthFilter -> CurrentUser Context"]
    AUTH --> CTRL["REST Controllers (PropertyAgent, BuyerWorkflow, Chat, UserProfile)"]

    CTRL -->|"Shared Read/Rank"| PROP["indexed_properties + property_embeddings + Commute Engine"]
    CTRL -->|"User-Scoped Reads/Writes"| UDB["app_users / user_property_state / user_property_comments / user_saved_stations"]
    CTRL -->|"Enqueue / Cancel (1 per user)"| JQ["scrape_job_requests (Outer User Job Queue)"]

    JQ -->|"Single Serial Worker"| DISP["ScrapeJobDispatcher"]
    DISP -->|"Phase 1 Discover -> Phase 2 Process"| SQ["scrape_queue + RightmoveScraperService"]
    SQ -->|"Loopback Only"| LLAMA["llama-server (:8081 GPU Vision/Chat, :8082 CPU Embed)"]
    DISP -->|"Save & Embed"| PROP
```

---

## 3. Cloudflare Tunnel & Internet Security Hardening

### 3.1 `cloudflared` Ingress & `Host` Header Handling
Route **only** the Spring Boot port in `cloudflared` (`~/.cloudflared/config.yml`):

```yaml
tunnel: <TUNNEL_UUID>
credentials-file: C:\Users\<user>\.cloudflared\<TUNNEL_UUID>.json

ingress:
  - hostname: homes.yourdomain.com
    service: http://127.0.0.1:8080
    originRequest:
      connectTimeout: 10s
      noTLSVerify: true
      # Do NOT set httpHostHeader: localhost!
  - service: http_status:404
```

> [!IMPORTANT]
> **Keep the public `Host` header intact:** `LocalRequestGuardFilter.java` checks that `Origin` matches `Host` on all state-changing (`POST`/`PUT`/`DELETE`) requests. If `cloudflared` rewrites `Host` to `localhost`, browsers sending `Origin: https://homes.yourdomain.com` will trigger `403 Cross-origin request rejected`. Instead, configure `ALLOWED_HOSTS=homes.yourdomain.com` in Spring Boot.

Never add tunnel ingress rules for:
- `:8081` (`llama-server` chat/vision)
- `:8082` (`llama-server` embeddings)
- `:11434` (Ollama)
- `:5432` (PostgreSQL — already bound to `127.0.0.1:5432` in `compose.yaml`)

### 3.2 Origin & Environment Configuration (`application.yml`)
Lock Spring Boot to loopback when `cloudflared` runs on the same host, and configure Cloudflare Access validation:

```yaml
server:
  address: ${SERVER_ADDRESS:127.0.0.1}
  port: ${SERVER_PORT:8080}
  forward-headers-strategy: native

property-agent:
  network:
    allow-lan-access: ${ALLOW_LAN_ACCESS:false}
    allowed-hosts: ${ALLOWED_HOSTS:homes.yourdomain.com}
  security:
    cloudflare-access:
      enabled: ${CF_ACCESS_ENABLED:false}
      team-domain: ${CF_ACCESS_TEAM_DOMAIN:} # e.g. https://yourteam.cloudflareaccess.com
      audience: ${CF_ACCESS_AUD:}           # Cloudflare Access Application AUD tag
      admin-emails: ${ADMIN_EMAILS:}        # Comma-separated ADMIN user emails
```

### 3.3 Origin JWT Verification (`CloudflareAccessAuthFilter`)
Cloudflare Zero Trust Access protects the edge, **and** the origin app validates the signed assertion on every request so a misconfigured Cloudflare rule can never expose unauthenticated data:
1. Extract `Cf-Access-Jwt-Assertion` header (or `CF_Authorization` cookie fallback).
2. Fetch and cache Cloudflare's public RSA/ECDSA keys from `${team-domain}/cdn-cgi/access/certs` (refreshing on unknown `kid` with a bounded cooldown).
3. Verify:
   - Signature using JWK public key
   - `iss == ${team-domain}`
   - `aud` array contains `${audience}`
   - `exp > now` (with small clock skew allowance)
   - Trusted `email` claim present
4. Resolve or auto-provision the row in `app_users`, update `last_seen_at` (throttled, e.g., at most once per 5 minutes per user), assign `ADMIN` if email is in `ADMIN_EMAILS` (otherwise `USER`), and bind a `CurrentUser(userId, email, displayName, role)` request attribute.
5. **Local Dev Bypass Guard:** Only allow skipping JWT verification when `cloudflare-access.enabled=false` AND the TCP peer (`request.getRemoteAddr()`) is a loopback address (`127.0.0.1` / `::1`) without `CF-Connecting-IP` / `X-Forwarded-For` proxy headers. If `CF-Connecting-IP` is present without a valid JWT when enabled, reject immediately with `401 Unauthorized`.

### 3.4 Endpoint RBAC Matrix (`USER` vs `ADMIN`)

| Endpoint / Feature | `USER` | `ADMIN` | Notes |
|---|---|---|---|
| `GET /`, `/property-media/**`, `/api/me`, `/api/properties/stations`, `/transit-map-data`, `/geocode`, `/suggestions`, `/rank`, `/semantic-search`, `/{id}`, `/{id}/price-history`, `/{id}/inspect`, `/{id}/commute-research` | Allow | Allow | Shared property catalog & scoring |
| `GET/PUT /api/me/preferences`, `GET/POST/PUT/DELETE /api/me/saved-stations` | Allow (Own) | Allow (Own) | Scoped to `CurrentUser.userId()` |
| `GET/PUT /{listingId}/workflow`, `GET /workflow-summary`, `GET/POST/PUT/DELETE /{listingId}/comments`, `POST /{listingId}/home-report*` | Allow (Own) | Allow (Own) | Scoped to `CurrentUser.userId()` |
| `POST /api/chat`, `POST /api/chat/stream` | Allow (`<= 1` stream/user) | **Unrestricted** (global cap only) | Global semaphore (4) still protects RTX 3050 |
| `POST /api/properties/scrape` | Allow (max 1 active/queued, coverage-gated, `<= 25 mi`) | **Unrestricted** (queue any area/filters anytime, multiple jobs allowed) | `ADMIN` sets `bypass_user_limit = TRUE` & supports `?force=true` |
| `GET /api/properties/scrape/jobs`, `GET /scrape-status`, `GET /scrape-events` | Allow | Allow | Other users' emails/userIds anonymized |
| `DELETE /api/properties/scrape/jobs/{jobId}` | Own job only | Any job | `ADMIN` can cancel any user's job |
| `POST /api/properties/scrape/resume`, `GET /scrape/queue-stats` | Status read | Allow | Resume/retry affects global `scrape_queue` |
| `POST /api/properties/reanalyze-llm`, `/reconcile-metadata`, `/embed-all`, `/scrape/schedule/trigger` | **Deny (403)** | Allow | Admin system maintenance |
| `GET /api/properties/logs`, `DELETE /api/properties/clear` | **Deny (403)** | Allow | Prevents log/secret leakage & DB wipe |

### 3.5 HTTP Security Headers, Cache Control & SSE Heartbeats
1. **`SecurityHeadersFilter`:** Emit on all responses:
   - `X-Frame-Options: DENY`
   - `Content-Security-Policy: default-src 'self'; img-src 'self' data: https:; style-src 'self' 'unsafe-inline' https:; script-src 'self' 'unsafe-inline' 'unsafe-eval'; connect-src 'self'; frame-ancestors 'none'` *(note: Alpine.js v3 requires `'unsafe-eval'` unless migrating to `@alpinejs/csp`; tile/map images require `img-src https:` if Leaflet/OSM tiles are enabled)*
   - `X-Content-Type-Options: nosniff`
   - `Referrer-Policy: no-referrer`
   - `Permissions-Policy: geolocation=(), microphone=(), camera=()`
2. **Private Media Caching (`WebMvcConfig.java`):**
   - Change `/property-media/**` from `CacheControl.maxAge(7, TimeUnit.DAYS).cachePublic()` to `.cachePrivate()` so shared Cloudflare CDN caches never retain responses from authenticated routes.
3. **Cloudflare 100s SSE Timeout Fix (`PropertyAgentController.streamScrapeEvents`, `ChatController.chatStream`):**
   - Cloudflare closes idle proxied connections after **100 seconds**.
   - Emit SSE keepalive comments (`: ping\n\n`) every **30 seconds** on open emitters.
   - Set response headers `Cache-Control: no-cache, no-transform` and `X-Accel-Buffering: no`.

### 3.6 AI, SSRF & Rate-Limiting Hardening
- **`ReadOnlySqlExecutor.java` Privacy Boundary:**
  - Today `describeSchema()` only filters out `flyway_schema_history`. In multi-user mode, **block and omit from schema introspection** all private/user tables: `app_users`, `user_property_state`, `user_property_comments`, `user_preferences`, `user_saved_stations`, `scrape_job_requests`, and `user_scrape_schedules` (plus `pg_catalog`, `information_schema`).
  - Reject any `run_sql` query referencing those identifiers in `validate(String sql)` so a user cannot prompt-inject the LLM into reading another user's comments, emails, or saved stations.
- **Chat Tool Scoping (`ChatToolSchemaRegistry.java` / `ChatAssistantService.java`):**
  - Hide/deny `get_logs` for non-`ADMIN` users.
  - Constrain `fetch_webpage` URLs to those returned by `web_search` in the same session (or explicitly provided by the user) to mitigate indirect prompt injection exfiltration from scraped listing descriptions.
  - Pin resolved IP / use a custom socket/address connector or disable `web-search-enabled` if public web browsing isn't needed remotely, eliminating TTL=0 DNS-rebinding windows in `WebSearchClient.java`.
- **Per-User GPU Fairness & Cloudflare WAF Rate Limits:**
  - Add per-user `Semaphore(1)` for regular `USER` accounts (`429 Too Many Requests` if a regular user opens >1 simultaneous AI chat stream), while `ADMIN` is exempt from the per-user limit (all streams remain bounded by the global `MAX_CONCURRENT_STREAMS = 4` protecting GPU VRAM).
  - Configure Cloudflare WAF Rate Limiting rules:
    - `/api/chat*`: e.g., 15 req/min per session/IP
    - `/api/properties/*/home-report*` & `/commute-research`: e.g., 10 req/min
    - `/api/properties/scrape*`: e.g., 10 req/min

---

## 4. Multi-User Data Model & Flyway Migration (`V8__multi_user_and_scrape_jobs.sql`)

### 4.1 Shared vs. Per-User Ownership

| Scope | Tables |
|---|---|
| **Shared Catalog** | `indexed_properties`, `property_embeddings`, `property_price_history`, `scrape_queue` |
| **User & Auth** | `app_users` |
| **Per-User Buyer State** | `user_property_state`, `user_property_comments` |
| **Per-User Preferences & Stations** | `user_preferences`, `user_saved_stations` |
| **Multi-User Job Queue** | `scrape_job_requests`, *(optional)* `user_scrape_schedules` |

### 4.2 Target Migration (`V8__multi_user_and_scrape_jobs.sql`)

```sql
-- 1. Users table (backed by Cloudflare Access identity or local dev admin)
CREATE TABLE IF NOT EXISTS app_users (
    user_id       VARCHAR(64) PRIMARY KEY,
    email         VARCHAR(255) NOT NULL UNIQUE,
    display_name  VARCHAR(128) NOT NULL,
    role          VARCHAR(16) NOT NULL DEFAULT 'USER', -- 'ADMIN' | 'USER'
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Seed default local/initial owner for migrating pre-existing single-user rows
INSERT INTO app_users (user_id, email, display_name, role)
VALUES ('local-admin', 'local-admin@localhost', 'Primary Admin', 'ADMIN')
ON CONFLICT (user_id) DO NOTHING;

-- 2. Migrate user_property_state PK from (listing_id) to (user_id, listing_id)
ALTER TABLE user_property_state
    ADD COLUMN IF NOT EXISTS user_id VARCHAR(64) NOT NULL DEFAULT 'local-admin';

ALTER TABLE user_property_state
    DROP CONSTRAINT IF EXISTS user_property_state_pkey;

ALTER TABLE user_property_state
    ADD CONSTRAINT pk_user_property_state PRIMARY KEY (user_id, listing_id);

ALTER TABLE user_property_state
    ADD CONSTRAINT fk_user_prop_state_user
    FOREIGN KEY (user_id) REFERENCES app_users(user_id) ON DELETE CASCADE;

DROP INDEX IF EXISTS idx_user_prop_shortlist_hidden;
CREATE INDEX idx_user_prop_user_shortlist_hidden
    ON user_property_state (user_id, shortlisted, hidden);

-- 3. Multi-entry timestamped comments per (user_id, listing_id)
CREATE TABLE IF NOT EXISTS user_property_comments (
    id          BIGSERIAL PRIMARY KEY,
    user_id     VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    listing_id  VARCHAR(255) NOT NULL,
    body        TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_user_prop_comments_lookup
    ON user_property_comments (user_id, listing_id, created_at DESC);

-- Migrate existing non-blank viewing_notes into initial comments
INSERT INTO user_property_comments (user_id, listing_id, body, created_at, updated_at)
SELECT user_id, listing_id, viewing_notes, updated_at, updated_at
FROM user_property_state
WHERE viewing_notes IS NOT NULL AND BTRIM(viewing_notes) <> '';

-- 4. Per-user saved target stations (multiple presets + 1 default per user)
CREATE TABLE IF NOT EXISTS user_saved_stations (
    id                BIGSERIAL PRIMARY KEY,
    user_id           VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    label             VARCHAR(64) NOT NULL,             -- e.g. 'Work', 'Partner Office'
    station_name      VARCHAR(128) NOT NULL,            -- e.g. 'Glasgow Central', 'Partick'
    transport_modes   VARCHAR(64) NOT NULL DEFAULT 'Train,Subway,Bus',
    max_commute_mins  INTEGER NOT NULL DEFAULT 45,
    is_default        BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order        INTEGER NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX idx_user_saved_stations_one_default
    ON user_saved_stations (user_id)
    WHERE is_default = TRUE;

CREATE INDEX idx_user_saved_stations_user
    ON user_saved_stations (user_id, sort_order ASC, id ASC);

-- 5. Per-user preferences synced across devices
CREATE TABLE IF NOT EXISTS user_preferences (
    user_id                     VARCHAR(64) PRIMARY KEY REFERENCES app_users(user_id) ON DELETE CASCADE,
    center_location             VARCHAR(128) NOT NULL DEFAULT 'Glasgow Central',
    radius_miles                DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    max_door_commute_mins       INTEGER NOT NULL DEFAULT 45,
    transport_modes_json        TEXT NOT NULL DEFAULT '["Train","Subway","Bus"]',
    min_services_per_hour       INTEGER NOT NULL DEFAULT 2,
    second_center_location      VARCHAR(128) DEFAULT '',
    max_second_commute_mins     INTEGER NOT NULL DEFAULT 45,
    second_transport_modes_json TEXT NOT NULL DEFAULT '["Train","Subway","Bus"]',
    max_price                   INTEGER NOT NULL DEFAULT 500000,
    min_bedrooms                INTEGER NOT NULL DEFAULT 1,
    property_types_json         TEXT NOT NULL DEFAULT '["Detached","Semi-Detached","Bungalow"]',
    dynamic_criteria_json       TEXT,
    theme                       VARCHAR(16) NOT NULL DEFAULT 'light',
    updated_at                  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 6. Multi-user scrape job request queue (1 RUNNING globally; USER capped at 1 active/queued, ADMIN + DAILY_SCHEDULE unrestricted)
CREATE TABLE IF NOT EXISTS scrape_job_requests (
    job_id                BIGSERIAL PRIMARY KEY,
    requested_by_user_id  VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    status                VARCHAR(24) NOT NULL DEFAULT 'QUEUED', -- QUEUED | RUNNING | COMPLETED | FAILED | CANCELLED
    bypass_user_limit     BOOLEAN NOT NULL DEFAULT FALSE,        -- TRUE for ADMIN & DAILY_SCHEDULE; FALSE for USER
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION,
    center_lon            DOUBLE PRECISION,
    radius_miles          DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '[]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    source                VARCHAR(24) NOT NULL DEFAULT 'MANUAL', -- MANUAL | DAILY_SCHEDULE | ADMIN
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    started_at            TIMESTAMPTZ,
    finished_at           TIMESTAMPTZ,
    newly_indexed_count   INTEGER NOT NULL DEFAULT 0,
    result_summary        VARCHAR(500),
    error_message         VARCHAR(1000)
);

CREATE INDEX idx_scrape_jobs_fifo
    ON scrape_job_requests (status, created_at ASC, job_id ASC);

CREATE UNIQUE INDEX idx_scrape_jobs_one_active_per_user
    ON scrape_job_requests (requested_by_user_id)
    WHERE status IN ('QUEUED', 'RUNNING') AND bypass_user_limit = FALSE;

-- 7. Coverage ledger used for geometric + filter superset gating (allow queueing only when widening search)
CREATE TABLE IF NOT EXISTS scrape_coverage_envelopes (
    coverage_id           BIGSERIAL PRIMARY KEY,
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION NOT NULL,
    center_lon            DOUBLE PRECISION NOT NULL,
    radius_miles          DOUBLE PRECISION NOT NULL,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '[]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    covered_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_scrape_coverage_recent
    ON scrape_coverage_envelopes (covered_at DESC);

-- 8. Per-user recurring daily schedule (1 schedule slot per user, auto-synced on widened search)
CREATE TABLE IF NOT EXISTS user_scrape_schedules (
    user_id               VARCHAR(64) PRIMARY KEY REFERENCES app_users(user_id) ON DELETE CASCADE,
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    run_hour_uk           INTEGER NOT NULL DEFAULT 4,   -- 0..23 Europe/London
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION,
    center_lon            DOUBLE PRECISION,
    radius_miles          DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '["Detached","Semi-Detached","Bungalow"]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    last_triggered_on     DATE,
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
```

> [!NOTE]
> **Home Report Visibility:** Keeping `home_report_*` columns inside `user_property_state` ensures any PDF a user uploads remains strictly private to that user. If future users collaborate as a household, introduce an optional `household_id` or extract a shared `property_home_reports` table.

---

## 5. Two-Tier Scrape Job Queue & Serial Dispatcher

The existing app already has an **inner** per-listing durable queue (`scrape_queue` from `V7__scrape_queue.sql`: Phase 1 discovers listings → Phase 2 processes Vision/LLM). Adding an **outer** user-level queue (`scrape_job_requests`) gives strict single-worker execution across users:

1. **Outer Queue (`scrape_job_requests`):** Holds whole user scrape requests (`center_location`, `radius_miles`, filters). At most **1 row globally** can be `RUNNING`, and the partial unique index guarantees at most **1 row per user** is `QUEUED` or `RUNNING`.
2. **Single Serial Worker (`ScrapeJobDispatcher`):**
   - Runs as a single daemon/virtual dispatcher loop (woken immediately when a job is submitted, or polled on a fallback interval).
   - Claims the oldest `QUEUED` job (`ORDER BY created_at ASC, job_id ASC`) atomically (`UPDATE ... SET status = 'RUNNING', started_at = NOW()`).
   - Invokes `RightmoveScraperService.scrapeAndIndexProperties(...)` (which runs Phase 1 discovery → writes unseen listings into `scrape_queue` → runs Phase 2 Vision/LLM/embeddings).
   - Marks the `scrape_job_requests` row `COMPLETED` / `FAILED` / `CANCELLED`, broadcasts an SSE update, and immediately loops to pick up the next `QUEUED` user job.
3. **Shared Catalog Benefit:** When User B queues *Paisley (10 mi)* after User A finishes *Glasgow Central (15 mi)*, overlapping properties are already in `indexed_properties`, so User B's job skips them in milliseconds and only runs Vision/LLM on missing homes.

```mermaid
sequenceDiagram
    participant UA as User A
    participant UB as User B
    participant API as Controller / Queue Repo
    participant DISP as ScrapeJobDispatcher (Single Worker)
    participant PIPE as RightmoveScraperService + llama-server

    UA->>API: POST /api/properties/scrape (Glasgow 15mi)
    API->>API: Insert scrape_job_requests #1 (QUEUED -> RUNNING)
    API-->>UA: 202 Accepted (#1 Active)
    DISP->>PIPE: Run Job #1 (Phase 1 + Phase 2)

    UB->>API: POST /api/properties/scrape (Paisley 10mi)
    API->>API: Insert scrape_job_requests #2 (QUEUED, pos=2)
    API-->>UB: 202 Accepted (#2 in Queue)

    UB->>API: POST /api/properties/scrape (Bearsden 10mi)
    API--xUB: 409 Conflict (Max 1 active/queued job per user)

    PIPE-->>DISP: Job #1 Done (indexed 85 homes)
    DISP->>API: Mark Job #1 COMPLETED; broadcast SSE
    DISP->>API: Pop Job #2 -> Mark RUNNING
    DISP->>PIPE: Run Job #2 (skips existing Glasgow homes, indexes Paisley delta)
    PIPE-->>DISP: Job #2 Done (indexed 12 new homes)
    DISP->>API: Mark Job #2 COMPLETED; broadcast SSE -> UB refreshes results
```

### Coverage-Gated Queueing (`USER` Restricted, `ADMIN` Unrestricted)
Before inserting into `scrape_job_requests`:
- **`ADMIN` (`role == ADMIN`):** **Completely unrestricted** — sets `bypass_user_limit = TRUE`, skips the 1-active/queued-job cap, skips coverage-gating (can queue any radius/filters or force re-scrape at any time), and jobs still drain serially 1-at-a-time through `ScrapeJobDispatcher`.
- **`USER` (`role == USER`):** Checked against `scrape_coverage_envelopes` (within freshness TTL, e.g., last 24h) plus currently `QUEUED` / `RUNNING` jobs. An existing envelope `(C_cov, R_cov, filters_cov)` **already covers** request `(C_req, R_req, filters_req)` iff **all 5** hold:
  1. **Geometric circle containment:** `haversineMiles(C_req, C_cov) + R_req <= R_cov` (within floating-point tolerance).
  2. **Provider superset:** `provider_cov == 'all' || provider_cov == provider_req`.
  3. **Property-type superset:** `types_cov` is empty (all types) OR contains every type in `types_req`.
  4. **Price ceiling superset:** `max_price_cov == 0 || (max_price_req > 0 && max_price_cov >= max_price_req)`.
  5. **Bedroom floor superset:** `min_bedrooms_cov <= min_bedrooms_req`.
- **`USER` Outcome:**
  - On the user's **initial search** (no fresh covering envelope yet), or whenever they **widen** beyond fresh coverage (larger/shifted radius, higher/uncapped `maxPrice`, lower `minBedrooms`, extra property type, wider portal provider), enqueue into `scrape_job_requests` (`bypass_user_limit = FALSE`, subject to `<= 25 mi` bound and max 1 active/queued job per user) AND upsert that user's `user_scrape_schedules` entry.
  - If the requested search is **already covered** by fresh DB coverage or an active/queued wider job, do **not** queue a redundant scrape — return `200 OK` (`alreadyCovered: true`, with the covering timestamp) and let the UI immediately rank the local DB.

### Widest-Search Daily Schedule Consolidation (`DailyScheduleConsolidator`)
Rather than running N overlapping daily scrapes for N users at 4:00 AM UK time:
1. Load all enabled rows from `user_scrape_schedules` (plus the global default schedule in `application.yml`).
2. **Merge into the minimal set of widest envelopes:**
   - Sort schedules largest-radius-first. Any circle `(C_b, R_b)` geometrically contained inside `(C_a, R_a)` (`haversineMiles(C_a, C_b) + R_b <= R_a`) is absorbed into A.
   - For merged envelopes (e.g., overlapping hubs), always compute the **widest** filter union across participating users:
     - `provider`: `'all'` if any user needs OTM + Rightmove (or distinct providers differ)
     - `property_types`: union (`ALL` if any user has empty/all types)
     - `max_price`: `0` (uncapped) if any user has `0`, else `MAX(max_price)`
     - `min_bedrooms`: `MIN(min_bedrooms)`
3. Enqueue the consolidated widest envelope(s) serially into `scrape_job_requests` (`source = 'DAILY_SCHEDULE'`, `bypass_user_limit = TRUE`), refreshing `scrape_coverage_envelopes` and `indexed_properties` for all users in one pass.

### Edge Cases & Recovery Rules
- **Startup crash recovery ordering:** On JVM boot, mark any stale `scrape_job_requests` row left in `RUNNING` as `QUEUED` (or `FAILED` if incomplete; marking stale `scrape_queue` `IN_PROGRESS` items `QUEUED` first lets them finish cleanly before starting new queued user jobs).
- **Non-admin bounds vs. `ADMIN` freedom:** Regular `USER` submissions are bounded (`radiusMiles <= 25.0`, max 1 `QUEUED`/`RUNNING` job via `bypass_user_limit = FALSE`, coverage-gated), whereas `ADMIN` is **completely unrestricted** (`bypass_user_limit = TRUE`, any radius up to 50 mi, multiple queued jobs allowed, `?force=true` / skip coverage check).
- **Replacing global `lastScrapedEnvelope`:** `ScrapeJobStateTracker` currently records one global `lastScrapedCenter/Radius`, which would falsely warn User B ("sliders exceed last scrape") right after User A scrapes a different town. Evaluate UI scope warnings against `scrape_coverage_envelopes` using the geometric + filter containment check above.

---

## 6. REST API Contract & SSE Event Schema

| Method & Path | Role | Request / Response Summary | Status Codes |
|---|---|---|---|
| `GET /api/me` | `USER+` | `{ userId, email, displayName, role, authMode }` | `200`, `401` |
| `GET /api/me/preferences` | `USER+` | User's persisted filters, saved default station, criteria, theme | `200` |
| `PUT /api/me/preferences` | `USER+` | Saves user's default filters/criteria/target station (`@Valid`) | `200`, `400` |
| `GET /api/me/saved-stations` | `USER+` | Ordered list of user's saved target stations (`isDefault` marked) | `200` |
| `POST /api/me/saved-stations` | `USER+` | Create saved station `{ label, stationName, transportModes, maxCommuteMins, isDefault }` | `201`, `400` |
| `PUT /api/me/saved-stations/{id}` | `USER+` | Update or promote to default (atomic switch of `is_default`) | `200`, `404` |
| `DELETE /api/me/saved-stations/{id}` | `USER+` | Delete user's saved station (ownership checked) | `200`, `404` |
| `GET /api/properties/{listingId}/comments` | `USER+` | List current user's comments for `listingId` (`id, body, createdAt, updatedAt`) | `200` |
| `POST /api/properties/{listingId}/comments` | `USER+` | Add comment `{ body }` (`@Size(min=1, max=4000)`) | `201`, `400` |
| `PUT /api/properties/{listingId}/comments/{commentId}` | `USER+` | Edit own comment (enforces `user_id = CurrentUser`) | `200`, `404` |
| `DELETE /api/properties/{listingId}/comments/{commentId}` | `USER+` | Delete own comment | `200`, `404` |
| `PUT /api/properties/{listingId}/workflow` | `USER+` | Update shortlist/hide/viewing status for `CurrentUser` | `200`, `400` |
| `GET /api/properties/workflow-summary` | `USER+` | Shortlisted / hidden / Home Report counts for `CurrentUser` | `200` |
| `POST /api/properties/scrape` | `USER+` | For `USER`: coverage-gated, `<= 25 mi`, max 1 active/queued (`bypass_user_limit = FALSE`). For `ADMIN`: **unrestricted** (`bypass_user_limit = TRUE`, skips coverage gate, unlimited queue/radius). | `200` (`alreadyCovered: true`), `202` (queued/started), `400`, `409` (`USER` already has 1 active/queued) |
| `GET /api/properties/scrape/jobs` | `USER+` | `{ activeJob, queuedJobs[], myJob, recentCompleted[] }` — anonymized (`ownerLabel: "You"` vs `"Another user"`) | `200` |
| `DELETE /api/properties/scrape/jobs/{jobId}` | `USER+` / `ADMIN` | Cancels `QUEUED` immediately or signals cancel if `RUNNING`. Rejects non-owner non-admin with `403`. | `200`, `403`, `404` |
| `GET/PUT /api/me/scrape-schedule` | `USER+` | View/save user's 1 recurring daily schedule target (auto-updated when widening search; consolidated daily into widest sweep) | `200`, `400` |

### Anonymized SSE `scrape-events` Payload
Extend SSE snapshots cleanly (without leaking other users' emails or personal criteria):
- `activeJobSummary`: `{ jobId, centerLocation, radiusMiles, isMine, phaseStep, percentComplete }`
- `queuedCount`: total jobs waiting in `scrape_job_requests`
- `myJob`: `{ jobId, status, queuePosition, centerLocation, radiusMiles }` or `null`

---

## 7. Frontend & UX Blueprint (Desktop & Mobile)

### 7.1 Header & Role-Aware Chrome
- Display a compact signed-in user badge in the header (`JL` avatar + display name + optional `ADMIN` pill).
- Conditionally render admin tools (`Clear DB`, `View Live Logs`, `Re-Scan All (LLM)`, `Sync Embeddings`) **only** when `currentUser.role === 'ADMIN'`.
- Keep all UI styling compatible with the bundled `src/main/resources/static/vendor/tailwind.min.css` (remember `FrontendAssetsRegressionTest` verifies every class in `index.html` exists in that CSS bundle).

### 7.2 Saved Target Stations & Synced Preferences UX
1. **Saved Station Preset Bar** (at top of Commute & Transit sidebar section):
   - Dropdown / pill row listing the user's saved stations (e.g. `⭐ Glasgow Central (45m)`, `🚆 Partick (30m)`, `🏢 Edinburgh Haymarket`).
   - Clicking a preset updates `filters.centerLocation`, `maxDoorToCentralCommuteMins`, and `transportModes`, then re-runs `/api/properties/rank` immediately (no re-scrape required — ranking already computes commutes dynamically per request!).
   - **`💾 Save Station`** action creates/updates a named station or sets it as the user's default across devices.
2. **Server-Backed Preference Sync:**
   - On `initApp()`, fetch `GET /api/me`, `GET /api/me/preferences`, and `GET /api/me/saved-stations` before the first `/rank` call.
   - Debounce preference saves (`PUT /api/me/preferences`, ~1s debounce) when filters/criteria change.
   - Namespace `localStorage` keys (`chat`, `panes`) by `userId` (`glasgow_property_chat_v1:${userId}`) so two users on one browser never mix chat history.

### 7.3 Scrape Queue Button & Live Queue UX
Replace the current binary *Fetch / Disabled* button with a 4-state control driven by `scrapeJobs.myJob` and `scrapeJobs.activeJob`:

| System & User State | Primary Button Label | Secondary Action |
|---|---|---|
| Search already covered (`alreadyCovered`) | `✓ Area Covered (Synced)` (no redundant scrape queued) | *(Auto-uses local DB; `ADMIN` sees `↻ Force Re-Scrape`)* |
| Uncovered / widened search; no job running | `🔄 Fetch New Listings` | — |
| Uncovered / widened search; another job running | `➕ Queue Widened Scrape (#2 in line)` | — |
| Your job is `QUEUED` (waiting) | `⏳ Your Scrape Queued (#2)` (disabled) | `✕ Cancel My Queue` |
| Your job is `RUNNING` | `🔄 Your Scrape Running...` (disabled) | `⏹ Stop Scrape` |

- Below the header progress bar, render a compact anonymized queue summary strip when `queuedCount > 0` or `myJob` is active:
  `Running: Glasgow Central (15 mi, Another user) • Next: #2 Bearsden (10 mi, You) [Cancel]`
- When SSE signals a user's queued job transitioned to `COMPLETED`, display a toast banner (*"Your queued scrape for Bearsden finished — +14 new homes added"*) and automatically trigger `runRanker()` + `loadSuggestions()`.

### 7.4 Per-User Shortlist, Viewing Status & Timestamped Comments
- Existing `All` / `⭐ Shortlisted (N)` / `🚫 Hidden (M)` tabs work identically, now isolated per `userId` via `user_property_state`.
- In the Property Detail Modal (`index.html`), upgrade the single notes textarea into a **Private Comments & Notes** feed:
  - Lock notice: `🔒 Private to your account — shortlist, comments, and Home Reports are never shared with other users.`
  - Quick comment composer (`Add a viewing note or reminder...`) + chronological comment cards with `Edit` / `Delete` for your own entries.
  - Card badge in results list showing comment count (e.g. `💬 2`) when `commentsCount > 0`.

---

## 8. Codebase Refactoring Touchpoints & Concurrency Pitfalls

| Area | File | Required Change / Trap to Avoid |
|---|---|---|
| **Auth / Security** | `LocalRequestGuardFilter.java` | Already supports `ALLOWED_HOSTS`; add `SecurityHeadersFilter` & `CloudflareAccessAuthFilter` right after it. Do not rewrite `Host` to `localhost` in `cloudflared`. |
| **Static Media Cache** | `WebMvcConfig.java` | Switch `/property-media/**` to `cachePrivate()`. |
| **Virtual Thread Context Loss** | `ChatController.java:172` | `Thread.ofVirtual().name("chat-sse-worker")` loses servlet `ThreadLocal` state! Capture `CurrentUser` on the HTTP request thread and pass it explicitly into `ChatAssistantService.chat(...)`. |
| **Chat Per-User Concurrency** | `ChatController.java:31` | Enforce per-user `Semaphore(1)` alongside global `MAX_CONCURRENT_STREAMS = 4`. |
| **Chat SQL Privacy Leak** | `ReadOnlySqlExecutor.java` | Block all `app_users`, `user_*`, `scrape_job_requests`, `pg_catalog`, `information_schema` tables in both `validate()` and `describeSchema()`. |
| **Chat Tools RBAC** | `ChatToolSchemaRegistry.java`, `ChatAssistantService.java` | Omit/block `get_logs` for non-`ADMIN`; pass `CurrentUser` into `update_buyer_workflow` and `trigger_fetch`. |
| **Workflow Isolation** | `BuyerWorkflowService.java`, `BuyerWorkflowController.java`, `UserPropertyStateRepository.java` | Migrate PK & queries to `(userId, listingId)`; update `fallbackMemoryStore` key in `BuyerWorkflowService` (`userId + ":" + listingId`). |
| **Ranker Isolation** | `PropertyAgentController.java` (`/rank`, `/{listingId}`) | Scope workflow hydration (`loadStatesForListings`) and `SHORTLISTED`/`HIDDEN` filters to `CurrentUser.userId()`. |
| **Scrape Queue & SSE** | `RightmoveScraperService.java`, `ScrapeJobStateTracker.java`, `PropertyAgentController.java` | Add `ScrapeJobDispatcher` consuming `scrape_job_requests`; anonymize SSE payloads; add 30s SSE keepalives; keep existing `ScrapeJobStatus` positional tests passing or update cleanly. |

---

## 9. Phased Rollout Plan, Verification Matrix & Cloudflare Setup

### Milestone 1 — Cloudflare Tunnel, JWT Auth, RBAC & Headers
- Implement `app_users`, `CloudflareAccessAuthFilter`, `CurrentUser`, `SecurityHeadersFilter`, `ADMIN` guards on `/clear`, `/logs`, `/reanalyze-llm`, `/embed-all`, `/reconcile-metadata`, `ReadOnlySqlExecutor` table denylist, SSE keepalives, and `cachePrivate()`.
- **Verify:** MockMvc tests covering JWT missing/invalid `401`, `USER` hitting `ADMIN` endpoints `403`, `ADMIN` allowed `200`, `run_sql` rejecting `SELECT * FROM user_property_comments`, loopback dev mode passing seamlessly.

### Milestone 2 — Per-User Workflow, Comments, Preferences & Saved Target Stations
- Apply migration tables (`user_property_state` PK change, `user_property_comments`, `user_saved_stations`, `user_preferences`), API endpoints (`/api/me*`, `/comments`), explicit `CurrentUser` propagation into `ChatController` virtual threads, and frontend preference/station sync + modal comments UI.
- **Verify:** Integration tests confirming User A's shortlist/hide/comments/saved stations are completely invisible to User B, `viewing_notes` migration preserves existing data, and `FrontendAssetsRegressionTest` passes against bundled `vendor/tailwind.min.css`.

### Milestone 3 — Multi-User Serialized Scrape Queue (`1 global running`, `1 per user`, Coverage-Gated)
- Add `scrape_job_requests` with partial unique index, `scrape_coverage_envelopes`, `ScrapeJobDispatcher`, `/api/properties/scrape` coverage-gated enqueueing, `/scrape/jobs` + `DELETE /scrape/jobs/{jobId}`, anonymized SSE updates, and multi-state scrape button UX.
- **Verify:** Concurrency & coverage tests confirming: (a) two simultaneous submits from the same user produce 1 queued/running + 1 `409 Conflict`; (b) a subset/narrower re-scrape returns `200 alreadyCovered` without queueing, while a widened radius/price/type enqueues cleanly; (c) two different users queue as `#1` and `#2` executing strictly serially; (d) User B cannot cancel User A's job (`403`); (e) `USER` radius >25 mi is rejected/clamped.

### Milestone 4 — Consolidated Widest-Search Daily Schedules *(+ Optional Household Sharing)*
- Enable `user_scrape_schedules` (1 recurring target per user, auto-updated when widening) and `DailyScheduleConsolidator`, which merges overlapping/subsumed schedules into the minimal set of **widest** filter/radius runs each morning at 4:00 AM UK time (with optional `household_id` linking later).
- **Verify:** Unit tests confirming multiple users' schedules (e.g., Glasgow 15 mi `£350k Detached` + Bearsden 5 mi `£500k Detached+Bungalow`) consolidate into the widest superset (`max_price=500000`, `min_bedrooms=min`, union property types, subsumed circles merged).

### Cloudflare Dashboard Checklist
*(See [CLOUDFLARE_SETUP_GUIDE.md](CLOUDFLARE_SETUP_GUIDE.md) for full step-by-step instructions, PowerShell env setup, verification steps, and troubleshooting.)*
1. Create Tunnel in Cloudflare Zero Trust (`Networks -> Tunnels`) and run `cloudflared` pointing `homes.yourdomain.com -> http://127.0.0.1:8080`.
2. Create Zero Trust Access Application (`Access -> Applications -> Self-hosted`) for `homes.yourdomain.com` with an Email OTP / Google / GitHub Allow policy listing authorized emails.
3. Copy the **Team Domain** and **Application Audience (`AUD`) Tag** into `CF_ACCESS_TEAM_DOMAIN` and `CF_ACCESS_AUD`; set `CF_ACCESS_ENABLED=true`, `ADMIN_EMAILS`, `ALLOWED_HOSTS=homes.yourdomain.com`, `SERVER_ADDRESS=127.0.0.1`, `ALLOW_LAN_ACCESS=false`.
4. Add WAF Rate Limiting rules on `/api/chat*`, `/api/properties/*/home-report*`, `/api/properties/*/commute-research`, and `/api/properties/scrape*`.

---

## 10. Locked Architecture Decisions (Ready for Implementation)

| Decision | Selected Policy | Status |
|---|---|---|
| **1. Authentication mechanism** | **Cloudflare Zero Trust Access** (`Cf-Access-Jwt-Assertion` edge + origin validation, free up to 50 users; loopback dev fallback on localhost) | **LOCKED** |
| **2. Home Report PDFs & valuations** | **Strictly private per user** (kept inside `(user_id, listing_id)` `user_property_state`) | **LOCKED** |
| **3. Scope of "1 user can schedule only 1"** | **`USER` quota vs `ADMIN` freedom:** Regular `USER` gets 1 initial uncovered scrape + max 1 active/queued job (queueing again only when widening beyond `scrape_coverage_envelopes`), synced to 1 `user_scrape_schedules` slot per user consolidated daily into the **widest** search; **`ADMIN` is unrestricted** (`bypass_user_limit = TRUE`) | **LOCKED** |
| **4. Role bounds (`USER` vs `ADMIN`)** | **Bounded for `USER`, unrestricted for `ADMIN`:** `USER` capped at `<= 25 mi` radius, coverage-gated, max 1 active/queued job, max 1 concurrent chat stream; **`ADMIN` completely unrestricted** across all quotas, radius, queue count, chat concurrency (global GPU cap 4), and maintenance/cancel controls | **LOCKED** |
| **5. Household / Partner collaboration** | **Strict 1-user isolation initially**; keep schema open for optional `household_id` later | **LOCKED** |
