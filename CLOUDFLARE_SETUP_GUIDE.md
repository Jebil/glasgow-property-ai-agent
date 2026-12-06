# Cloudflare Tunnel & Zero Trust Access Setup Guide

Step-by-step production configuration guide for exposing the **Glasgow Property AI Agent** safely over the internet using **Cloudflare Tunnel** (`cloudflared`) and **Cloudflare Zero Trust Access** (Free tier for up to 50 users), aligned with the origin-side security controls implemented across [application.yml](src/main/resources/application.yml), [LocalRequestGuardFilter.java](src/main/java/com/glasgow/propertyagent/config/LocalRequestGuardFilter.java), [CloudflareAccessAuthFilter.java](src/main/java/com/glasgow/propertyagent/config/CloudflareAccessAuthFilter.java), and [WebMvcConfig.java](src/main/java/com/glasgow/propertyagent/config/WebMvcConfig.java).

---

## Prerequisites

- A domain added to your Cloudflare account with DNS managed by Cloudflare (for example, `jebilkuruvila.online` or `yourdomain.com`).
- **Cloudflare Zero Trust Free plan** activated at `https://one.dash.cloudflare.com/` (`\$0/month` for up to 50 Access users; Cloudflare may require a payment method on file for anti-abuse verification).
- A chosen public hostname, e.g., `homes.jebilkuruvila.online` (or `homes.yourdomain.com`).

---

## Step 1 — Create the Cloudflare Tunnel & Install `cloudflared`

1. Open **Cloudflare Zero Trust Dashboard** (`one.dash.cloudflare.com`) → **Networks** → **Tunnels** → **Create a tunnel**.
2. Choose **Cloudflared** → name the tunnel (e.g. `glasgow-homes-aws` or `glasgow-homes-pc`) → click **Save tunnel**.
3. On **Install and run a connector**, pick the OS where the Spring Boot app runs:

### Option A — Ubuntu / AWS EC2 (Recommended for Option 3 Hybrid)
Running `cloudflared` on EC2 creates an outbound-only tunnel so your AWS Security Group needs **zero open inbound ports** (`:22`, `:80`, `:443` can all stay closed):
```bash
# Add Cloudflare's apt repository (Ubuntu 24.04 Noble / 22.04 Jammy)
sudo mkdir -p --mode=0755 /usr/share/keyrings
curl -fsSL https://pkg.cloudflare.com/cloudflare-main.gpg | sudo tee /usr/share/keyrings/cloudflare-main.gpg >/dev/null
echo "deb [signed-by=/usr/share/keyrings/cloudflare-main.gpg] https://pkg.cloudflare.com/cloudflared $(lsb_release -cs) main" | sudo tee /etc/apt/sources.list.d/cloudflared.list

sudo apt-get update && sudo apt-get install -y cloudflared
sudo cloudflared service install <YOUR_TUNNEL_TOKEN>
```
Verify on the Cloudflare dashboard that the connector status changes to **HEALTHY**.

### Option B — Windows (Local PC Hosting)
- Open an **Administrator PowerShell** and install `cloudflared`:
  ```powershell
  winget install --id Cloudflare.cloudflared
  ```
- Run the exact service installation command displayed in the Cloudflare dashboard (it embeds your unique tunnel token):
  ```powershell
  cloudflared.exe service install <YOUR_TUNNEL_TOKEN>
  ```
- Verify on the Cloudflare dashboard that the connector status changes to **HEALTHY**. Running as a Windows service starts the tunnel automatically across reboots.

---

## Step 2 — Add the Public Hostname Route

1. In your tunnel's **Public Hostname** tab → **Add a public hostname**:
   - **Subdomain:** `homes`
   - **Domain:** `yourdomain.com`
   - **Path:** *(leave blank)*
   - **Service Type:** `HTTP`
   - **URL:** `127.0.0.1:8080`
2. Expand **Additional application settings** → **HTTP Settings**:
   - **HTTP Host Header:** **LEAVE BLANK** *(critical)*.
     > [LocalRequestGuardFilter.java](src/main/java/com/glasgow/propertyagent/config/LocalRequestGuardFilter.java) verifies that browser `Origin` matches `Host` (`homes.yourdomain.com`) to prevent CSRF and DNS rebinding. Rewriting `Host` to `localhost` in `cloudflared` causes `POST`/`PUT`/`DELETE` requests from `https://homes.yourdomain.com` to fail with `403 Cross-origin request rejected`.
   - Keep timeout defaults as-is (the Spring Boot SSE endpoints emit 30-second keepalive comments and set `Cache-Control: no-cache, no-transform` + `X-Accel-Buffering: no`).
3. Click **Save hostname** (Cloudflare automatically creates the proxied CNAME DNS record).

---

## Step 3 — Protect the App with Cloudflare Zero Trust Access

1. Locate your **Team Domain**:
   - Navigate to **Zero Trust** → **Settings** → **Custom Pages** (or **Settings** → **General**).
   - Copy your team domain host, e.g., `myteam.cloudflareaccess.com` (either bare domain or `https://...` works).
2. Confirm Login Methods (**Zero Trust** → **Settings** → **Authentication** → **Login methods**):
   - **One-time PIN** (email verification code) works out of the box.
   - Optionally configure **Google** or **GitHub** OAuth for single-click login.
3. Create the Access Application:
   - Go to **Access** → **Applications** → **Add an application** → **Self-hosted**.
   - **Application name:** `Glasgow Property AI Agent`
   - **Session Duration:** `24 hours` (or `7 days`)
   - **Application domain:** `homes` + `yourdomain.com` *(leave Path empty so `/`, `/api/**`, and `/property-media/**` are all gated)*.
   - Click **Next**.
4. Create an **Allow** Policy:
   - **Policy name:** `Authorized Buyers`
   - **Action:** `Allow`
   - **Include rules → Emails:** explicitly list your admin email and each invited user email (e.g., `you@gmail.com`, `friend@gmail.com`).
   - Do **not** add an "Everyone" rule.
   - Click **Next**.
5. Cookie & Setup Settings:
   - Keep **HTTP Only** enabled and **SameSite Cookie Attribute** as `Lax` (required for same-origin `fetch` and `EventSource` SSE streams).
   - Leave **Enable Binding Cookie** off if mobile users switch between Wi-Fi and cellular IPs frequently.
   - Click **Add application**.
6. **Copy the Application Audience (`AUD`) Tag**:
   - Re-open your newly created application → **Overview** tab.
   - Copy the **Application Audience (AUD) Tag** for `CF_ACCESS_AUD`.

---

## Step 4 — SSL/TLS, Caching & WAF Rate Limiting

In the standard **Cloudflare Dashboard** (`dash.cloudflare.com`) for `yourdomain.com`:

1. **SSL/TLS → Edge Certificates**:
   - Enable **Always Use HTTPS**.
   - Set **Minimum TLS Version** to `TLS 1.2` (or `TLS 1.3`).
2. **Caching → Configuration**:
   - Keep default caching; `/property-media/**` already sets `Cache-Control: private` in [WebMvcConfig.java](src/main/java/com/glasgow/propertyagent/config/WebMvcConfig.java), and SSE streams send `no-cache, no-transform`.
3. **Security → WAF → Rate limiting rules** *(Free tier includes 1 custom rate-limiting rule)*:
   - **Rule name:** `Protect AI and Scrape APIs`
   - **If incoming requests match:**
     - `Hostname` equals `homes.yourdomain.com`
     - **AND** (`URI Path` starts with `/api/chat` **OR** `URI Path` starts with `/api/properties/scrape` **OR** `URI Path` contains `/home-report` **OR** `URI Path` contains `/commute-research`)
   - **When rate exceeds:** `20 requests` per `10 seconds` *(or plan equivalent window)*
   - **With the same characteristics:** `IP`
   - **Action:** `Block` for `10 seconds` *(or minimum plan duration)*.

---

## Authentication Modes (Config-Driven)

Authentication is controlled cleanly via environment variables in [application.yml](src/main/resources/application.yml#L103-L113):

- **Default Local Mode (`CF_ACCESS_ENABLED=false`, `LOCAL_AUTH_ENABLED=true`):**
  Cloudflare Access is **disabled by default**. On startup, the UI prompts for local administrator credentials (`LOCAL_ADMIN_USERNAME=admin`, `LOCAL_ADMIN_PASSWORD=N011KNWS` unless overridden), issuing an `HttpOnly` `PA_LOCAL_SESSION` cookie and also accepting HTTP Basic Auth on `/api/*`.
- **Cloudflare Tunnel Mode (`CF_ACCESS_ENABLED=true`):**
  Switches authentication to Cloudflare Zero Trust Access JWTs (`Cf-Access-Jwt-Assertion` / `CF_Authorization`) with per-user isolation for every invited email.

---

## Step 5 — Origin Environment Variables & Spring Boot Launch

All flags map directly to [application.yml](src/main/resources/application.yml#L100-L109):

| Environment Variable | Production Value | Purpose |
|---|---|---|
| `SERVER_ADDRESS` | `127.0.0.1` | Bind Spring Boot to loopback only so LAN/external traffic cannot bypass Cloudflare |
| `ALLOW_LAN_ACCESS` | `false` | Restrict `LocalRequestGuardFilter` to loopback + `ALLOWED_HOSTS` |
| `ALLOWED_HOSTS` | `homes.yourdomain.com` | Whitelist public hostname in `LocalRequestGuardFilter` (comma-separated if multiple) |
| `CF_ACCESS_ENABLED` | `true` | Enforce RS256/RS384/RS512 JWKS JWT verification on requests in `CloudflareAccessAuthFilter` |
| `CF_ACCESS_TEAM_DOMAIN` | `myteam.cloudflareaccess.com` | JWKS discovery host (`https://<team>/cdn-cgi/access/certs`) & JWT `iss` check |
| `CF_ACCESS_AUD` | `<64-char-hex-AUD-tag>` | Verifies JWT `aud` matches your Access Application |
| `ADMIN_EMAILS` | `you@gmail.com` | Comma-separated emails granted `ADMIN` role; all other authenticated emails receive `USER` |
| `CF_ACCESS_ALLOW_LOCAL_BYPASS` | `true` *(optional)* | Allows direct `http://localhost:8080` local-admin access only when `CF-Connecting-IP` and `X-Forwarded-For` are absent |

> [!IMPORTANT]
> Ensure PostgreSQL (`5432`) and local `llama-server` instances (`8081`, `8082`) remain bound strictly to `127.0.0.1` and are **never** added to Cloudflare Tunnel Public Hostnames.

### Example Windows PowerShell Launch Script

Save or run in PowerShell before launching Spring Boot:

```powershell
$env:SERVER_ADDRESS = "127.0.0.1"
$env:ALLOW_LAN_ACCESS = "false"
$env:ALLOWED_HOSTS = "homes.yourdomain.com"

$env:CF_ACCESS_ENABLED = "true"
$env:CF_ACCESS_ALLOW_LOCAL_BYPASS = "true"
$env:CF_ACCESS_TEAM_DOMAIN = "myteam.cloudflareaccess.com"
$env:CF_ACCESS_AUD = "<paste-your-aud-tag-here>"
$env:ADMIN_EMAILS = "you@gmail.com"

# Optional if PostgreSQL credentials differ from defaults:
# $env:SPRING_DATASOURCE_PASSWORD = "..."

mvn spring-boot:run
```

On startup, Flyway automatically applies migrations `V8__app_users.sql`, `V9__user_multiuser_state.sql`, `V10__multi_user_scrape_jobs.sql`, and `V11__user_scrape_schedules.sql` against PostgreSQL.

---

## Step 6 — Verification Checklist

1. **Edge Auth Gate:** Open `https://homes.yourdomain.com` in an Incognito window → Cloudflare Zero Trust Access login challenge appears before any app assets load.
2. **Admin Verification:**
   - Sign in with an email listed in `ADMIN_EMAILS`.
   - Confirm header displays your display name + **`ADMIN`** pill and shows **Tools**, **Clear Properties DB**, **Force Re-Scrape**, and **Logs**.
   - Check `https://homes.yourdomain.com/api/me` → returns `"role": "ADMIN"` and `"authMode": "CLOUDFLARE_ACCESS"`.
3. **Standard User Isolation & RBAC:**
   - Sign in from another browser/incognito profile with an allowed non-admin email.
   - Confirm `/api/me` returns `"role": "USER"`.
   - Confirm admin actions (`DELETE /api/properties/clear?confirm=true`, `GET /api/properties/logs`) return `403 Forbidden`.
   - Shortlist a home, add a private comment, save a target station, and verify those changes do not appear under the admin user's account.
4. **Live Streaming Check:**
   - Send a prompt in the AI Chat Assistant (verifies `/api/chat/stream` SSE over Cloudflare).
   - Start a scrape and verify real-time `/api/properties/scrape-events` updates + the anonymized multi-user queue strip.

---

## Troubleshooting

| Symptom | Likely Cause | Fix |
|---|---|---|
| `403 Unexpected Host header` | `ALLOWED_HOSTS` omits your domain | Set `ALLOWED_HOSTS=homes.yourdomain.com` |
| `403 Cross-origin request rejected` | Tunnel `HTTP Host Header` rewritten to `localhost` | Leave **HTTP Host Header** blank in Tunnel Public Hostname HTTP Settings |
| `401 Missing or invalid Cloudflare Access JWT` | Wrong `CF_ACCESS_AUD` or `CF_ACCESS_TEAM_DOMAIN`, or Access App Path set too narrowly | Verify **AUD Tag** on the Self-hosted App Overview tab and leave **Path** empty |
| `502 Bad Gateway` | Spring Boot not listening on `127.0.0.1:8080` | Confirm Spring Boot is running on port `8080` and `SERVER_ADDRESS=127.0.0.1` |
| Signed in as `USER` instead of `ADMIN` | Email mismatch in `ADMIN_EMAILS` | Check `"email"` returned by `/api/me` and add that exact email to `ADMIN_EMAILS` |
