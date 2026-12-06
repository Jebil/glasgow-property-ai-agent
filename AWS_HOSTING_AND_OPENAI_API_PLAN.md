# AWS Free Tier Hosting, Cloudflare Optionality & OpenAI-Compatible LLM API Plan

> **Status:** **Option 3 (Hybrid) Selected** — Architecture Deep Dive & Phased Plan (research snapshot as of **December 2026**)  
> **Scope:** Running the Glasgow Property AI Agent (`Java 25` + `Spring Boot 4.1.2` + `PostgreSQL 17 / pgvector`) on AWS Free Tier, using **Cloudflare for public web ingress/auth (`homes.jebilkuruvila.online`) + Tailscale for private home-GPU LLM access**, and standardizing the LLM layer on the **OpenAI API spec** (`Local llama-server` $\leftrightarrow$ `Google Gemini` $\leftrightarrow$ `AWS Bedrock`).

---

## 1. Executive Summary & Quick Answers

### 1.1 Do We Need Cloudflare At All?
**No — Cloudflare is completely optional.** Cloudflare currently solves three jobs in our multi-user design (see [CLOUDFLARE_SETUP_GUIDE.md](file:///c:/Dev/glasgow-property-ai-agent/CLOUDFLARE_SETUP_GUIDE.md)), and every single one of them has a clean zero-Cloudflare alternative:

1. **Public HTTPS & Ingress (`homes.jebilkuruvila.online`)**
   - *With Cloudflare:* Outbound `cloudflared` tunnel (`\$0`, zero open inbound EC2 ports, avoids an ~\$18–\$22/mo AWS Application Load Balancer).
   - *Without Cloudflare:* **Caddy** on EC2 (automatic Let's Encrypt TLS on port `443` in ~5 lines of config, `\$0`) or **AWS CloudFront + ACM** (`\$0` Always-Free 1 TB/month egress).
2. **Authentication & Multi-User Access**
   - *With Cloudflare:* Cloudflare Zero Trust Access (Free up to 50 users; already wired up in Milestones 1–4 via `property-agent.security.cloudflare-access.*`).
   - *Without Cloudflare:* App-managed login (`property-agent.security.cloudflare-access.enabled=false`, local username/password already working in [application.yml](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/application.yml#L103-L113), extendable to multi-user registration/OAuth2) or **AWS Cognito** (10,000 Monthly Active Users Always-Free, standard OIDC JWTs).
3. **Connecting AWS EC2 Back to Your Home PC GPU (`llama-server`)**
   - *With Cloudflare:* Publicly reachable `https://llm.jebilkuruvila.online/v1` protected by a Cloudflare Access Service Token (`CF-Access-Client-Id` / `CF-Access-Client-Secret`) + `Bearer` API key.
   - *Without Cloudflare (often cleaner for GPU-to-EC2 traffic):* **Tailscale** (Free Personal tier) creates an encrypted WireGuard private mesh between your EC2 instance and your home PC. Your home GPU is **never exposed to the public internet**, works behind ISP CGNAT/dynamic IPs with zero router port-forwarding, and requires no domain DNS for the LLM link.
   - *With Cloud LLM (Gemini / AWS Bedrock):* EC2 makes standard outbound HTTPS calls directly to Google or AWS — **neither Cloudflare nor Tailscale is needed** for the LLM link.

### 1.2 Is `pgvector` Available in AWS Free Tier?
**Yes — natively supported and completely free of extra licensing cost.**

- **Engine Support:** **Amazon RDS for PostgreSQL 15, 16, and 17** includes the `pgvector` extension (`0.8.0+` depending on minor version) with full **`USING hnsw`** index support. Enable it with `CREATE EXTENSION IF NOT EXISTS vector;` (or automatically via Flyway [V1__baseline_schema.sql](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/db/migration/V1__baseline_schema.sql#L47-L62)).
- **Free Tier Eligibility:** RDS `db.t4g.micro` / `db.t3.micro` (1 GiB RAM, 20 GB SSD) qualifies under AWS Free Tier (both legacy 12-month Free Tier 750 hrs/mo and credit-based Free Plans).
- **HNSW Memory Sizing Reality Check:**
  - General AWS/pgvector advice warns that **massive** HNSW workloads (100,000–1,000,000+ vectors) will OOM on a 1 GiB micro RDS instance because HNSW graph traversals prefer staying resident in memory.
  - For **this application's Glasgow property dataset**, our vectors are `vector(768)` ([V1__baseline_schema.sql](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/db/migration/V1__baseline_schema.sql#L53)):
    - Raw `768 × 4 bytes` = **3 KB per chunk** (assume ~5–15 chunks per property = ~15–45 KB raw + ~1.5–2× HNSW graph overhead).
    - **1,000 properties (~10,000 chunks):** ~30 MB raw vectors, ~50–80 MB total HNSW index.
    - **5,000 properties (~50,000 chunks):** ~150 MB raw vectors, ~250–320 MB total HNSW index.
  - **Verdict:** A realistic Glasgow property database fits comfortably inside RDS `db.t4g.micro` (1 GiB RAM) as long as we keep `shared_buffers` reasonable and avoid indexing huge multi-hundred-thousand-property national datasets on a micro instance.

---

## 2. Selected Architecture: Option 3 (Hybrid "Best of Both Worlds")

After comparing **Option 1 (All Cloudflare)**, **Option 2 (Zero Cloudflare)**, and **Option 3 (Hybrid)**, **Option 3 is the recommended & selected target architecture**:

- **Public Web Front Door (`homes.jebilkuruvila.online`) $\rightarrow$ Cloudflare Tunnel (`cloudflared`) + Cloudflare Access:** Reuses 100% of Milestones 1–4 multi-user JWT auth, keeps **zero open inbound ports** on EC2, avoids an ~\$18–\$22/mo AWS ALB, shields a tiny 1 GiB/2 GiB EC2 behind Cloudflare WAF/TLS, and fits the multi-subdomain `jebilkuruvila.online` strategy cleanly.
- **Compute & Database $\rightarrow$ AWS Free Tier (`eu-west-2` London):** Spring Boot + Chromium on EC2 connected to a private **RDS PostgreSQL 17 (`pgvector`)** instance.
- **Private LLM Backplane (`EC2` $\leftrightarrow$ `Home PC GPU`) $\rightarrow$ Tailscale (Free Personal Tier) + Tiny Local Caddy Proxy (Stage 1):** Direct encrypted WireGuard mesh between EC2 and your home PC, with **pure env-var cutover to Google Gemini or AWS Bedrock (Stage 2)** for 24/7 AI uptime when the home PC is asleep or turned off.

### Why Option 3 Beats Both "All Cloudflare" and "Zero Cloudflare"

1. **Avoids Cloudflare's Hard 100-Second `524` Timeout on Slow Vision / LLM Calls:**
   - Cloudflare Free/Pro proxy hard-kills any HTTP request waiting >100 seconds for response headers (`HTTP 524 A Timeout Occurred`).
   - In [application.yml](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/application.yml#L61), `LLAMACPP_TIMEOUT_SECONDS` is already **`120`**, and non-streaming `postChatJson` calls in [LlamaCppApiClient.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L276-L292) (floorplan/photo vision, structured scoring, Home Report extraction) can exceed 100 seconds on a local GPU under load.
   - **Tailscale** has no HTTP proxy middlebox and no 100-second timeout, while keeping `:8081`/`:8082` completely off the public internet.
2. **Avoids Rebuilding Auth & Exposing Port `443` on a Micro EC2:**
   - Dropping Cloudflare entirely (Option 2) discards Milestones 1–4 Cloudflare Zero Trust Access login (forcing Cognito or custom user management) and exposes ports `80`/`443` on a tiny `t3.micro`/`t4g.small` directly to internet scanners and TLS overhead.
3. **Built-In UK Residential Fallback for Rightmove + Clean Cloud LLM Path:**
   - Because **Tailscale** already connects EC2 to your home UK PC for the GPU, it also gives a zero-cost UK residential exit-node fallback if Rightmove's WAF blocks AWS `eu-west-2` IPs.
   - When you later want 24/7 AI uptime without keeping your home PC powered on, swapping env vars switches EC2 straight to **Google Gemini** or **AWS Bedrock** over outbound HTTPS.

### Head-to-Head Scorecard

| Criterion | Option 1: All Cloudflare (`homes.` + `llm.`) | Option 2: Zero Cloudflare (EC2 + Caddy + Tailscale) | **Option 3 (Selected): Hybrid (Cloudflare Web + Tailscale GPU)** |
| :--- | :---: | :---: | :---: |
| **Monthly Hosting Cost (AWS Free Tier)** | **\$0** | **\$0** | **\$0** |
| **Zero Open Inbound Ports on EC2** | Yes | No (`80`/`443` open) | **Yes** |
| **Reuses Milestones 1–4 Multi-User Auth** | Yes | No (needs Cognito or custom users) | **Yes** |
| **Immune to Cloudflare 100s `524` LLM Timeout** | **No (breaks slow vision calls)** | Yes | **Yes** |
| **Home GPU Never Exposed to Public Internet** | No (edge-gated public URL) | Yes | **Yes** |
| **Built-In Fallback if Rightmove Blocks AWS IP** | No | Yes (Tailscale home egress) | **Yes (Tailscale home egress)** |
| **Zero-Code Swap to Gemini / Bedrock Later** | Yes (after Phase 1) | Yes (after Phase 1) | **Yes (after Phase 1)** |
| **Multi-Subdomain `jebilkuruvila.online` Ready** | Yes | Manual Caddy per app | **Yes (1 tunnel, N subdomains)** |

### Target Architecture Diagram

```text
Internet Users
  │  HTTPS (Cloudflare WAF + Zero Trust Access Login)
  ▼
Cloudflare Edge (homes.jebilkuruvila.online)
  │  Outbound cloudflared tunnel (ZERO open inbound ports on AWS)
  ▼
AWS EC2 (eu-west-2 London) — Spring Boot + Chromium + cloudflared + Tailscale
  ├──► AWS RDS PostgreSQL 17 + pgvector (Private VPC subnet, no public IP)
  ├──► Local EBS /property-media (Phase 1)  ──► S3 later if desired
  └──► OpenAI-Compatible AI Client (LlamaCppApiClient refactored)
          │
          ├── STAGE 1 (Free Local GPU — Primary via Tailscale):
          │   http://<home-tailscale-ip>:8080/v1  (Private WireGuard, no 100s timeout)
          │   └── Home PC Caddy/LiteLLM ──► :8081 (chat/vision) & :8082 (embeddings)
          │
          └── STAGE 2 (24/7 Cloud Cutover — Pure Env-Var Swap):
              ├── Google Gemini: https://generativelanguage.googleapis.com/v1beta/openai
              └── AWS Bedrock:   https://bedrock-runtime.eu-west-2.amazonaws.com/openai/v1
```

---

## 3. AWS Free Tier Deep Dive (Constraints, Memory & Traps)

### 3.1 AWS Account Free Tier Model (July 15, 2025 Cutoff)
AWS replaced the classic 12-month Free Tier with a **credit-based Free Plan** for newer accounts:

| Account Created | AWS Free Tier Model | Best Compute & DB Options | Key Watchout |
| :--- | :--- | :--- | :--- |
| **On / after July 15, 2025** | **Credit-Based Free Plan:** \$100 signup credits + up to \$100 activity credits (\$200 total, valid up to 6 months) | EC2 **`t4g.small` (2 GiB)**, `t3.small` (2 GiB), `c7i-flex.large` (4 GiB), `m7i-flex.large` (8 GiB); RDS **`db.t4g.micro`** | Credits deduct hourly against instance cost; larger instances burn credits faster. |
| **Before July 15, 2025** | **Legacy 12-Month Free Tier** | **750 hrs/mo EC2** `t3.micro` or `t2.micro` (**1 GiB RAM**), **30 GB `gp3` EBS**, **750 hrs/mo RDS** `db.t4g.micro`/`db.t3.micro` (**1 GiB RAM**, **20 GB SSD**), **5 GB S3** | Strict **1 GiB RAM** limit on `t3.micro` requires DB offload to RDS + swap + tuned JVM/Chrome. |

*(Target AWS Region: **`eu-west-2` (London)** — lowest latency to Rightmove/OnTheMarket, UK `postcodes.io`, and your home PC.)*

### 3.2 Codebase Footprint & Memory Math
From auditing [pom.xml](file:///c:/Dev/glasgow-property-ai-agent/pom.xml), [compose.yaml](file:///c:/Dev/glasgow-property-ai-agent/compose.yaml), [application.yml](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/application.yml), and [HeadlessChromeService.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/scraping/HeadlessChromeService.java):

- **Stack:** Java 25, Spring Boot 4.1.2 (virtual threads enabled), Flyway (`V1`–`V11`), PostgreSQL 17 + `pgvector`.
- **Memory breakdown:**
  - **Spring Boot JVM:** ~350–500 MB total process RSS even with `-Xmx384m` (heap + metaspace + direct buffers + Netty/Tomcat).
  - **Headless Chromium (Rightmove):** Spikes **300–600 MB RAM** during `--dump-dom` / CDP page loads (`MAX_DUMP_DOM_BYTES = 15 MB`, `IDLE_SHUTDOWN_MINUTES = 5` in [HeadlessChromeService.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/scraping/HeadlessChromeService.java#L56-L58)). *(OnTheMarket uses direct HTTP and does not launch Chrome.)*
  - **PostgreSQL 17 + pgvector:** ~250–400 MB RAM when co-located.

**Sizing Verdict:**
- Running **JVM + Chromium + PostgreSQL** on a **1 GiB `t3.micro`** will **OOM-crash** during Rightmove scrapes.
- **On Legacy 12-Month Free Tier (1 GiB EC2):**
  1. **Offload DB to AWS RDS PostgreSQL 17 (`db.t4g.micro`)** — moves PostgreSQL RAM completely off EC2 onto its own separate 1 GiB RDS Free Tier instance.
  2. **Tune EC2 (`t3.micro`):**
     - Add a **2 GB swap file** on the 30 GB Free Tier `gp3` root volume (absorbs short Chromium RSS spikes safely).
     - Launch JAR with `-Xms256m -Xmx384m -XX:+UseSerialGC` (SerialGC minimizes memory overhead on 1–2 vCPU micro instances).
     - Set `spring.docker.compose.enabled=false` (prevents Spring Boot from invoking Docker Compose at startup).
     - Set `property-agent.chrome.persistent-cdp=false` (launches Chromium per Rightmove batch and tears it down immediately rather than holding 300+ MB idle for 5 minutes).
- **On Credit-Based Free Plan (2 GiB+ EC2):**
  - Run **`t4g.small` (2 GiB RAM, ~\$12/mo)** + **RDS `db.t4g.micro` (~\$13/mo)** — or even self-host PostgreSQL 17 Docker on `t4g.small` for ~\$12/mo total — comfortably within \$100–\$200 credits for 6+ months with headroom for persistent Chrome.

### 3.3 Media Storage (`/property-media/**`)
Downloaded listing photos and floorplans currently write to local filesystem and serve at `/property-media/**`.
- **Phase 1 (Simplest, \$0):** Store on EC2's 30 GB `gp3` EBS volume (e.g., `/var/lib/property-agent/media`) with periodic pruning/size cap.
- **Phase 2 (Stateless EC2 upgrade):** Introduce a storage abstraction writing/serving images via **AWS S3** (5 GB Free Tier), making EC2 completely stateless and replaceable.

### 3.4 Four Critical AWS Cost & Operational Traps
1. **CPU Credit Overages (`t3` / `t4g`):** AWS enables **`unlimited`** CPU credit mode by default; heavy Chromium scraping or PDF extraction can silently accrue overage charges. **Always switch the EC2 instance CPU Credit Specification to `standard`.**
2. **Public IPv4 Billing:** AWS charges **~\$3.65/month per public IPv4 address** beyond Free Tier limits (Legacy Free Tier allows 750 hrs/mo for 1 attached in-use EC2 IPv4). **Never assign a public IP to RDS** — keep RDS in a private VPC subnet reachable only by the EC2 Security Group.
3. **Day-1 Billing Guardrail:** Create an **AWS Budgets alert for `\$1.00/month`** (forecasted & actual email notification) before provisioning any resources.
4. **Rightmove Datacenter IP Blocking (`eu-west-2`):** Rightmove's Akamai/Cloudflare WAF blocks AWS datacenter IPs far more aggressively than UK residential IPs (OnTheMarket direct HTTP is typically unaffected).
   - **Plan:** Test a live Rightmove scrape immediately upon standing up `eu-west-2` EC2. If blocked, route Rightmove HTTP/Chrome egress over a tiny residential proxy or Tailscale exit node on your UK home connection while keeping the app, scheduler, OTM scraping, and PostgreSQL 24/7 on AWS.

---

## 4. Exposing Home PC Dual `llama-server` (`:8081` & `:8082`) on the OpenAI API Spec

Currently, [application.yml](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/application.yml#L57-L61) expects two separate local processes:
- `:8081` — Chat + Vision (`qwen3.5`)
- `:8082` — Embeddings (`nomic-embed-text`)

Both already implement OpenAI endpoints (`/v1/chat/completions`, `/v1/embeddings`, `/v1/models`). Below are the **three ways** to expose them as **one unified OpenAI-compatible API** reachable from AWS EC2:

### Option A: Cloudflare Tunnel Path Routing (`https://llm.jebilkuruvila.online/v1`)
*Zero extra software on your home PC — uses `cloudflared` + `--api-key`.*

```yaml
# Home PC ~/.cloudflared/config.yml
ingress:
  - hostname: llm.jebilkuruvila.online
    path: /v1/embeddings
    service: http://127.0.0.1:8082
  - hostname: llm.jebilkuruvila.online
    service: http://127.0.0.1:8081
  - service: http_status:404
```
- Start both `llama-server` instances with `--api-key <STRONG_SECRET>`.
- Put `llm.jebilkuruvila.online` behind a **Cloudflare Access Policy** allowing **only a Service Token** (free on Cloudflare Zero Trust).
- AWS EC2 sends `CF-Access-Client-Id`, `CF-Access-Client-Secret`, and `Authorization: Bearer <STRONG_SECRET>`. Unauthorized requests are blocked at Cloudflare's edge before touching your home router or GPU.

### Option B: Tailscale Private Mesh + Tiny Reverse Proxy (Zero Cloudflare, Never Public)
*Recommended if you want to skip Cloudflare entirely and only your AWS EC2 box needs the home GPU.*

1. Install **Tailscale** (Free Personal plan) on both your home PC and your AWS EC2 instance.
2. Run a tiny **Caddy** (or Nginx) config locally on the home PC bound to its Tailscale IP (`100.x.y.z:8080`):
   ```caddyfile
   http://100.x.y.z:8080 {
       handle /v1/embeddings* {
           reverse_proxy 127.0.0.1:8082
       }
       handle {
           reverse_proxy 127.0.0.1:8081
       }
   }
   ```
3. EC2 calls `http://100.x.y.z:8080/v1`.
   - Zero public DNS, zero open router ports, zero public internet exposure, end-to-end WireGuard encryption.

### Option C: LiteLLM Proxy Gateway (Home PC or EC2)
Run a lightweight **LiteLLM Proxy** container (`ghcr.io/berriai/litellm`) behind either Option A (Cloudflare) or Option B (Tailscale):
- Unifies `:8081` + `:8082` under one `/v1/*` API including a **merged `GET /v1/models` list**.
- Supports **automatic fallback routing**: if your home PC is turned off, sleeping, or overloaded, LiteLLM can automatically fail over chat/vision requests to **Google Gemini** or **AWS Bedrock** without restarting Spring Boot.

| Criterion | Option A: `cloudflared` Paths | Option B: Tailscale + Caddy | Option C: LiteLLM Proxy |
| :--- | :--- | :--- | :--- |
| Public Internet Exposure | Behind Cloudflare Access Service Token | **None (private WireGuard mesh)** | Behind Cloudflare or Tailscale |
| Extra Home Software | None | Tailscale + Caddy | LiteLLM container |
| Merged `/v1/models` across `:8081`/`:8082` | No (hits `:8081` only) | Configurable or static JSON | **Yes (native)** |
| Auto-Fallback to Gemini / Bedrock | No | No | **Yes (native)** |
| Needs Cloudflare? | Yes | **No** | Optional |

---

## 5. Codebase Audit: 6 Gaps Blocking Zero-Code Swaps (`llama-server` $\leftrightarrow$ Gemini $\leftrightarrow$ Bedrock)

Inspecting [LlamaCppApiClient.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java) and [PropertyEmbeddingService.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java) shows that our AI client is **already ~80% generic OpenAI-compatible** (SSE streaming, OpenAI tool calls, `response_format: json_schema`, and multimodal `image_url` data URIs).

However, **6 specific gaps** currently block a pure env-var swap to **Google Gemini** or **AWS Bedrock**:

### Gap 1: Hardcoded `/v1/...` URI Prefix
- **Where:** [LlamaCppApiClient.java#L229](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L229) (`/v1/models`), [L279](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L279) & [L302](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L302) (`/v1/chat/completions`), [L505](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L505) (`/v1/embeddings`).
- **Why it breaks cloud providers:**
  - **Google Gemini OpenAI endpoint:** `https://generativelanguage.googleapis.com/v1beta/openai` (append `/chat/completions`, NOT `/v1/chat/completions`).
  - **AWS Bedrock OpenAI endpoint:** `https://bedrock-runtime.<region>.amazonaws.com/openai/v1` (appending `/v1/...` creates `/openai/v1/v1/chat/completions` $\rightarrow$ HTTP `404`).
- **Fix:** Normalize configured base URLs to include their version root (auto-appending `/v1` only when a bare host/port is supplied for backward compatibility), then call relative `/chat/completions`, `/embeddings`, and `/models`.

### Gap 2: Non-Standard `chat_template_kwargs` Payload Field
- **Where:** [LlamaCppApiClient.java#L605-L608](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L605-L608) injects `"chat_template_kwargs": {"enable_thinking": false}` whenever `think == false`.
- **Why it breaks cloud providers:** Strict OpenAI validators (Google Gemini and AWS Bedrock) reject unknown top-level JSON fields with **HTTP `400 Bad Request`**.
- **Fix:** Gate behind a config boolean `property-agent.ai.llamacpp.send-chat-template-kwargs` (`true` for local `llama-server`, `false` for Gemini/Bedrock/LiteLLM), with optional `reasoning-effort` mapping where supported.

### Gap 3: Single Shared `apiKey` & No Custom Edge Headers
- **Where:** [LlamaCppApiClient.java#L96-L107](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L96-L107) accepts one `api-key` shared by both `chatRestClient` and `embedRestClient`.
- **Why it matters:**
  - Hybrid setups (e.g., **Gemini/Bedrock for Chat + Local `:8082` for Embeddings**) require separate keys (`chat-api-key` and `embedding-api-key`, falling back to `api-key`).
  - Cloudflare Access Option A requires sending `CF-Access-Client-Id` and `CF-Access-Client-Secret` HTTP headers alongside `Authorization: Bearer ...`.
- **Fix:** Support `chat-api-key`, `embedding-api-key`, and optional Cloudflare Service Token / extra HTTP headers cleanly on both `RestClient` instances and the streaming `HttpRequest.Builder`.

### Gap 4: Fixed `vector(768)` Schema + Hardcoded Nomic Prefix
- **Where:**
  - [V1__baseline_schema.sql#L53](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/db/migration/V1__baseline_schema.sql#L53): `embedding vector(768)`
  - [PropertyEmbeddingService.java#L31](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java#L31): `EXPECTED_EMBEDDING_DIMS = 768`
  - [PropertyEmbeddingService.java#L146](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java#L146): `"search_query: " + query.trim()` (Nomic-specific task prefix!)
- **Good news:** Both **Google Gemini** (`gemini-embedding-001` / `text-embedding-004`) and **AWS Bedrock** (`amazon.titan-embed-text-v2:0`) support **Matryoshka `dimensions: 768`**, so **zero database migration (`V12`) is required**!
- **Fix:**
  1. Add optional `embedding-dimensions` (e.g., `768`) to the `/embeddings` JSON body when configured (`> 0`).
  2. Externalize `property-agent.ai.embedding-query-prefix` (`"search_query: "` for Nomic, `""` for Gemini/Titan).
  3. **Operational rule:** Whenever you switch embedding models (e.g., `nomic-embed-text` $\rightarrow$ `gemini-embedding-001`), vector spaces change — run a one-time `POST /api/properties/embed-all` (or `TRUNCATE property_embeddings` + re-embed) so every stored vector matches the new model.

### Gap 5: Model Discovery & Health Checks (`/models`)
- **Where:** [LlamaCppApiClient.java#L228-L264](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java#L228-L264) checks `GET /models` for `isModelInstalled(...)`.
- **Why it breaks:**
  - Gemini returns `models/gemini-2.5-flash` while config usually specifies `gemini-2.5-flash`.
  - Under Option A (`cloudflared` path routing), `GET /v1/models` hits `:8081` (chat) and won't list `:8082`'s `nomic-embed-text`.
  - Scoped Bedrock/cloud keys may disallow `/models` listing.
- **Fix:** Strip leading `models/` when matching IDs, and add `skip-model-discovery: true` so cloud/split-proxy deployments trust configured model IDs without failing startup readiness checks.

### Gap 6: Gemini vs. AWS Bedrock Dialect Notes
- **Google Gemini OpenAI API (`https://generativelanguage.googleapis.com/v1beta/openai`):**
  - Supports `Bearer <GEMINI_API_KEY>`, SSE streaming, function/tool calling, `response_format: json_schema`, base64 `image_url` vision, and `dimensions: 768` on embeddings out of the box — **closest 1:1 drop-in**, plus Gemini has a generous free tier API key for Phase 4 dry-runs.
- **AWS Bedrock OpenAI-Compatible Endpoint (`https://bedrock-runtime.<region>.amazonaws.com/openai/v1`):**
  - Supports **Bedrock API Keys** (`Bearer <BEDROCK_API_KEY>`, no custom AWS SigV4 Java signer required!).
  - Verify per-model capabilities when choosing a Bedrock chat/vision model (e.g., Amazon Nova / Claude / Qwen / Llama on Bedrock): confirm whether the selected model supports `json_schema` vs. `json_object` (we should make `strict`/`json_object` fallback configurable) and verify whether OpenAI `/embeddings` is active in `eu-west-2` or if LiteLLM / Gemini embeddings are preferable.

### Target Zero-Code Swap Profiles (Post-Refactor Env Vars)

```properties
# --- PROFILE 1A: Home PC via Tailscale (No Cloudflare) ---
AI_CHAT_PROVIDER=llamacpp
AI_EMBEDDING_PROVIDER=llamacpp
LLAMACPP_CHAT_URL=http://100.x.y.z:8080/v1
LLAMACPP_EMBED_URL=http://100.x.y.z:8080/v1
LLAMACPP_API_KEY=<home-llama-secret>
LLAMACPP_SEND_CHAT_TEMPLATE_KWARGS=true
LLAMACPP_SKIP_MODEL_DISCOVERY=true
EMBEDDING_QUERY_PREFIX=search_query: 

# --- PROFILE 1B: Home PC via Cloudflare Tunnel + Access Service Token ---
LLAMACPP_CHAT_URL=https://llm.jebilkuruvila.online/v1
LLAMACPP_EMBED_URL=https://llm.jebilkuruvila.online/v1
LLAMACPP_API_KEY=<home-llama-secret>
LLAMACPP_CF_ACCESS_CLIENT_ID=<service-token-id>
LLAMACPP_CF_ACCESS_CLIENT_SECRET=<service-token-secret>
LLAMACPP_SEND_CHAT_TEMPLATE_KWARGS=true
LLAMACPP_SKIP_MODEL_DISCOVERY=true
EMBEDDING_QUERY_PREFIX=search_query: 

# --- PROFILE 2: Google Gemini (Pure Env-Var Swap) ---
LLAMACPP_CHAT_URL=https://generativelanguage.googleapis.com/v1beta/openai
LLAMACPP_EMBED_URL=https://generativelanguage.googleapis.com/v1beta/openai
LLAMACPP_API_KEY=<gemini-api-key>
AI_VISION_MODEL=gemini-2.5-flash
AI_RANKING_MODEL=gemini-2.5-flash
AI_EMBEDDING_MODEL=gemini-embedding-001
LLAMACPP_SEND_CHAT_TEMPLATE_KWARGS=false
LLAMACPP_EMBEDDING_DIMENSIONS=768
LLAMACPP_SKIP_MODEL_DISCOVERY=true
EMBEDDING_QUERY_PREFIX=

# --- PROFILE 3: AWS Bedrock OpenAI Endpoint (Pure Env-Var Swap) ---
LLAMACPP_CHAT_URL=https://bedrock-runtime.eu-west-2.amazonaws.com/openai/v1
LLAMACPP_API_KEY=<bedrock-api-key>
AI_VISION_MODEL=<bedrock-vision-model-id>
AI_RANKING_MODEL=<bedrock-chat-model-id>
LLAMACPP_SEND_CHAT_TEMPLATE_KWARGS=false
LLAMACPP_SKIP_MODEL_DISCOVERY=true
```

---

## 6. Phased Implementation Plan

### Phase 1 — Harden the OpenAI Client in Code (Repo Changes Only, Tested Locally)
1. Refactor [LlamaCppApiClient.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/LlamaCppApiClient.java):
   - Normalize base URLs (`http://127.0.0.1:8081` $\rightarrow$ `/v1` fallback while preserving `/v1beta/openai` and `/openai/v1` unchanged).
   - Gate `chat_template_kwargs` behind `property-agent.ai.llamacpp.send-chat-template-kwargs`.
   - Add separate `chat-api-key`, `embedding-api-key`, `cf-access-client-id`, `cf-access-client-secret`, `embedding-dimensions`, and `skip-model-discovery` settings + `models/` prefix stripping.
2. Externalize `"search_query: "` in [PropertyEmbeddingService.java](file:///c:/Dev/glasgow-property-ai-agent/src/main/java/com/glasgow/propertyagent/service/ai/PropertyEmbeddingService.java).
3. Wire all new properties into [application.yml](file:///c:/Dev/glasgow-property-ai-agent/src/main/resources/application.yml) with safe local defaults so existing local behavior does not change.
4. Add targeted unit tests verifying generated URLs, headers, and JSON payloads across Local `llama-server`, Gemini, and Bedrock profiles.

### Phase 2 — Expose Home PC Dual `llama-server` (`:8081` + `:8082`) Privately (Option 3 Default)
- **Primary (Tailscale + Caddy on Home PC):** Install **Tailscale** on the home PC and configure a lightweight **Caddy** reverse proxy listening on `http://<home-tailscale-ip>:8080` routing `/v1/embeddings*` $\rightarrow$ `127.0.0.1:8082` and `/*` $\rightarrow$ `127.0.0.1:8081`, keeping your GPU completely off the public internet and immune to Cloudflare's 100s `524` timeout.
- *(Optional Alternative / Auto-Failover)*: Run **LiteLLM Proxy** (Option C) behind Tailscale if you want merged `/v1/models` and automatic cloud fallback to Gemini/Bedrock when the home PC is asleep.
- Verify `/v1/chat/completions` and `/v1/embeddings` over Tailscale via `curl`.

### Phase 3 — Package & Deploy to AWS Free Tier (`eu-west-2` London, Option 3 Default)
1. Add `application-aws.yml` Spring profile (`spring.docker.compose.enabled=false`, `property-agent.chrome.persistent-cdp=false`, `property-agent.security.cloudflare-access.enabled=true`, RDS JDBC env vars, media storage directory).
2. Add production build/run artifacts (`Dockerfile` or `systemd` unit) using `-Xms256m -Xmx384m -XX:+UseSerialGC`.
3. Provision AWS (`eu-west-2`):
   - Create **`\$1.00/month` AWS Budgets alert**.
   - Launch **RDS PostgreSQL 17 (`db.t4g.micro`)** in a private VPC subnet (no public IP); verify Flyway runs `V1`–`V11` and `CREATE EXTENSION vector` + HNSW index succeed.
   - Launch **EC2 (`t3.micro` or `t4g.small`)**, set CPU credits to **`standard`**, add 2 GB swap, install Chromium + Java 25 + **Tailscale** (outbound backplane to home PC GPU) + **`cloudflared`** (`homes.jebilkuruvila.online` $\rightarrow$ `127.0.0.1:8080`, zero open inbound ports).
4. Smoke-test **OnTheMarket + Rightmove** scraping from `eu-west-2` (verify whether Rightmove accepts AWS IP or needs Tailscale home-PC egress fallback) and end-to-end AI chat/vision/embeddings.

### Phase 4 — Cloud LLM Cutover Dry-Run (Gemini / AWS Bedrock)
1. Swap environment variables on EC2 (or locally) to **Google Gemini** (`gemini-2.5-flash` + `gemini-embedding-001` at `768` dims) or **AWS Bedrock**.
2. Run `POST /api/properties/embed-all` to re-index all property embeddings in the new 768-dim vector space.
3. Verify streaming chat, agent tool calling, structured JSON scoring, photo/floorplan vision analysis, and semantic hybrid search.

---

## 7. Decisions Status
1. **Ingress, Auth & LLM Transport:** **Decided — Option 3 (Hybrid):** Cloudflare Tunnel + Access for `homes.jebilkuruvila.online` web ingress/auth + Tailscale private WireGuard mesh for EC2 $\leftrightarrow$ Home PC GPU (avoiding the 100s `524` timeout), with env-var cutover to Gemini / AWS Bedrock later.
2. **Git Hygiene:** Committing Milestones 1–4 + current plan now before starting **Phase 1**.
3. **Open Before Phase 3 (AWS Provisioning):** Confirm whether your AWS account was created **before** or **on/after July 15, 2025** (`t3.micro` 1 GiB + RDS vs. credit-based `t4g.small` 2 GiB), and whether you want simple **Caddy** (Option B) or **LiteLLM** (Option C, automatic cloud fallback when home PC is off) on your home Tailscale endpoint.
