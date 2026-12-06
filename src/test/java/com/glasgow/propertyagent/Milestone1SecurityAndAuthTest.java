package com.glasgow.propertyagent;

import com.glasgow.propertyagent.config.CloudflareAccessAuthFilter;
import com.glasgow.propertyagent.config.SecurityHeadersFilter;
import com.glasgow.propertyagent.controller.ChatController;
import com.glasgow.propertyagent.controller.GlobalApiExceptionHandler;
import com.glasgow.propertyagent.controller.LocalAuthController;
import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.controller.UserProfileController;
import com.glasgow.propertyagent.entity.AppUserEntity;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.repository.AppUserRepository;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.security.AppUserService;
import com.glasgow.propertyagent.security.CloudflareAccessJwtVerifier;
import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.LocalSessionAuthService;
import jakarta.servlet.http.Cookie;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.PropertyEmbeddingService;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.CommuteAdvisoryService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.ReadOnlySqlExecutor;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.scraping.OnTheMarketPortalClient;
import com.glasgow.propertyagent.service.scraping.PropertyMediaService;
import com.glasgow.propertyagent.service.scraping.RightmovePortalClient;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Milestone 1: Cloudflare Zero Trust Access JWT validation, USER vs ADMIN RBAC,
 * HTTP security headers, ReadOnlySqlExecutor privacy denylist, and bounded chat concurrency.
 */
class Milestone1SecurityAndAuthTest {

    private final ObjectMapper om = new ObjectMapper();

    private static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        return gen.generateKeyPair();
    }

    private static String toUnsignedB64Url(BigInteger val) {
        byte[] raw = val.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            byte[] stripped = new byte[raw.length - 1];
            System.arraycopy(raw, 1, stripped, 0, stripped.length);
            raw = stripped;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private String buildJwksJson(String kid, RSAPublicKey pub) throws Exception {
        Map<String, Object> key = Map.of(
            "kid", kid,
            "kty", "RSA",
            "alg", "RS256",
            "use", "sig",
            "n", toUnsignedB64Url(pub.getModulus()),
            "e", toUnsignedB64Url(pub.getPublicExponent())
        );
        return om.writeValueAsString(Map.of("keys", List.of(key)));
    }

    private String signRs256Jwt(String kid, PrivateKey privateKey, Map<String, Object> payload) throws Exception {
        String headerJson = om.writeValueAsString(Map.of("alg", "RS256", "typ", "JWT", "kid", kid));
        String payloadJson = om.writeValueAsString(payload);
        Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
        String signingInput = urlEnc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
            + "."
            + urlEnc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + urlEnc.encodeToString(sig.sign());
    }

    @Test
    void jwtVerifierValidatesRs256SignatureAndRejectsTamperedOrInvalidClaims() throws Exception {
        KeyPair kp = generateRsaKeyPair();
        KeyPair otherKp = generateRsaKeyPair();
        String jwks = buildJwksJson("cf-k1", (RSAPublicKey) kp.getPublic());

        CloudflareAccessJwtVerifier verifier = new CloudflareAccessJwtVerifier(
            om, "https://myteam.cloudflareaccess.com", "aud-tag-1", () -> jwks
        );

        long now = Instant.now().getEpochSecond();
        String validToken = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
            "iss", "https://myteam.cloudflareaccess.com",
            "aud", List.of("aud-tag-1"),
            "exp", now + 300,
            "sub", "sub-alice",
            "email", "Alice@Example.com",
            "name", "Alice"
        ));

        CloudflareAccessJwtVerifier.VerifiedClaims claims = verifier.verify(validToken);
        assertEquals("alice@example.com", claims.email());
        assertEquals("Alice", claims.displayName());
        assertEquals("sub-alice", claims.subject());

        // Wrong signature key
        String wrongSig = signRs256Jwt("cf-k1", otherKp.getPrivate(), Map.of(
            "iss", "https://myteam.cloudflareaccess.com",
            "aud", List.of("aud-tag-1"),
            "exp", now + 300,
            "email", "alice@example.com"
        ));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(wrongSig));

        // Expired
        String expired = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
            "iss", "https://myteam.cloudflareaccess.com",
            "aud", List.of("aud-tag-1"),
            "exp", now - 300,
            "email", "alice@example.com"
        ));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(expired));

        // Wrong audience
        String wrongAud = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
            "iss", "https://myteam.cloudflareaccess.com",
            "aud", List.of("other-aud"),
            "exp", now + 300,
            "email", "alice@example.com"
        ));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(wrongAud));

        // Wrong issuer
        String wrongIss = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
            "iss", "https://evil.cloudflareaccess.com",
            "aud", List.of("aud-tag-1"),
            "exp", now + 300,
            "email", "alice@example.com"
        ));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(wrongIss));

        // Missing email
        String missingEmail = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
            "iss", "https://myteam.cloudflareaccess.com",
            "aud", List.of("aud-tag-1"),
            "exp", now + 300,
            "sub", "sub-no-email"
        ));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(missingEmail));
    }

    @Test
    void cloudflareAccessFilterEnforcesAuthRbacAndSecurityHeaders() throws Exception {
        KeyPair kp = generateRsaKeyPair();
        String jwks = buildJwksJson("cf-k1", (RSAPublicKey) kp.getPublic());
        CloudflareAccessJwtVerifier verifier = new CloudflareAccessJwtVerifier(
            om, "https://myteam.cloudflareaccess.com", "aud-tag-1", () -> jwks
        );

        Map<String, AppUserEntity> userStore = new ConcurrentHashMap<>();
        AppUserRepository userRepo = (AppUserRepository) Proxy.newProxyInstance(
            AppUserRepository.class.getClassLoader(),
            new Class<?>[]{AppUserRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "findByEmailIgnoreCase" -> userStore.values().stream()
                    .filter(u -> ((String) args[0]).equalsIgnoreCase(u.getEmail()))
                    .findFirst();
                case "save" -> {
                    AppUserEntity u = (AppUserEntity) args[0];
                    userStore.put(u.getUserId(), u);
                    yield u;
                }
                default -> null;
            }
        );
        AppUserService appUserService = new AppUserService(userRepo, "boss@example.com");
        CloudflareAccessAuthFilter authFilter = new CloudflareAccessAuthFilter(true, true, verifier, appUserService);
        SecurityHeadersFilter securityHeadersFilter = new SecurityHeadersFilter();

        IndexedPropertyRepository propRepo = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "count" -> 1L;
                case "findAll", "findAllMetadataJson", "findAllStationUpgradeProjections" -> List.of();
                case "findById" -> Optional.<IndexedPropertyEntity>empty();
                default -> null;
            }
        );
        ScrapeJobStateTracker tracker = new ScrapeJobStateTracker(propRepo);
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        PropertyEmbeddingService embedStub = new PropertyEmbeddingService(null, null, om, "http://127.0.0.1:11434", "nomic-embed-text") {
            @Override public boolean isEmbeddingInProgress() { return false; }
        };
        OllamaAgentService ollamaStub = new OllamaAgentService(om, null, "http://127.0.0.1:11434", "gemma4:e2b", "gemma4:e2b");
        RightmoveScraperService scraperStub = new RightmoveScraperService(
            propRepo, tracker, new RightmovePortalClient(null, stationService, om, "Test"),
            new OnTheMarketPortalClient(om, "Test"), null, new PropertyMediaService()
        );
        Path tempLog = Files.createTempFile("m1-auth-test", ".log");
        Files.writeString(tempLog, "2026-12-06T12:00:00Z INFO startup ok\n", StandardCharsets.UTF_8);

        PropertyAgentController propertyController = new PropertyAgentController(
            propRepo, stationService, ollamaStub, scraperStub, embedStub,
            new PropertyMetadataCache(), new BuyerWorkflowService(), new HomeReportAnalyzerService(),
            new GlasgowSchoolAndAreaService(om), new CommuteAdvisoryService(stationService, ollamaStub),
            om, null
        );
        propertyController.setLogFilePath(tempLog);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new UserProfileController(), propertyController)
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .addFilters(securityHeadersFilter, authFilter)
            .build();

        try {
            // 1. Proxied remote request without JWT -> 401 + security headers
            mvc.perform(get("/api/me").header("CF-Connecting-IP", "203.0.113.10"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().exists("Content-Security-Policy"));

            // 2. Bad JWT -> 401
            mvc.perform(get("/api/me").header("Cf-Access-Jwt-Assertion", "not.a.jwt"))
                .andExpect(status().isUnauthorized());

            // 3. Valid USER JWT -> /api/me=USER, /stations=200, all ADMIN endpoints=403
            long now = Instant.now().getEpochSecond();
            String userJwt = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
                "iss", "https://myteam.cloudflareaccess.com",
                "aud", List.of("aud-tag-1"),
                "exp", now + 300,
                "email", "alice@example.com",
                "name", "Alice"
            ));

            mvc.perform(get("/api/me").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("USER"))
                .andExpect(jsonPath("$.authMode").value("CLOUDFLARE_ACCESS"))
                .andExpect(jsonPath("$.email").value("alice@example.com"));

            mvc.perform(get("/api/properties/stations").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isOk());

            mvc.perform(get("/api/properties/logs").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(delete("/api/properties/clear?confirm=true").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/properties/reanalyze-llm").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/properties/reconcile-metadata").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/properties/embed-all").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/properties/scrape/resume").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());
            mvc.perform(post("/api/properties/scrape/schedule/trigger").header("Cf-Access-Jwt-Assertion", userJwt))
                .andExpect(status().isForbidden());

            // 4. Valid ADMIN JWT -> /api/me=ADMIN & admin endpoints succeed
            String adminJwt = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
                "iss", "https://myteam.cloudflareaccess.com",
                "aud", List.of("aud-tag-1"),
                "exp", now + 300,
                "email", "boss@example.com",
                "name", "Boss"
            ));

            mvc.perform(get("/api/me").header("Cf-Access-Jwt-Assertion", adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("ADMIN"));

            mvc.perform(get("/api/properties/logs").header("Cf-Access-Jwt-Assertion", adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lines[0]").value("2026-12-06T12:00:00Z INFO startup ok"));

            // 5. Direct loopback 127.0.0.1 without proxy headers -> local-admin dev bypass
            mvc.perform(get("/api/me").with(req -> {
                req.setRemoteAddr("127.0.0.1");
                return req;
            }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value("local-admin"))
                .andExpect(jsonPath("$.role").value("ADMIN"));
        } finally {
            Files.deleteIfExists(tempLog);
        }
    }

    @Test
    void readOnlySqlExecutorBlocksPrivateMultiUserAndSystemTables() {
        List<String> blocked = List.of(
            "SELECT * FROM app_users",
            "SELECT * FROM \"user_property_state\" LIMIT 10",
            "SELECT body FROM user_property_comments",
            "SELECT * FROM user_preferences",
            "SELECT * FROM user_saved_stations",
            "SELECT * FROM scrape_job_requests",
            "SELECT * FROM scrape_coverage_envelopes",
            "SELECT * FROM user_scrape_schedules",
            "SELECT * FROM flyway_schema_history",
            "SELECT * FROM information_schema.tables",
            "SELECT * FROM pg_catalog.pg_tables"
        );
        for (String sql : blocked) {
            assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate(sql),
                "Should reject restricted table query: " + sql);
        }
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate(
            "SELECT listing_id, price_gbp FROM indexed_properties LIMIT 5"
        ));
    }

    @Test
    void chatAssistantAndControllerEnforceRbacAndBoundedUserConcurrency() throws Exception {
        KeyPair kp = generateRsaKeyPair();
        String jwks = buildJwksJson("cf-k1", (RSAPublicKey) kp.getPublic());
        CloudflareAccessJwtVerifier verifier = new CloudflareAccessJwtVerifier(
            om, "https://myteam.cloudflareaccess.com", "aud-tag-1", () -> jwks
        );
        AppUserService appUserService = new AppUserService(null, "boss@example.com");
        CloudflareAccessAuthFilter authFilter = new CloudflareAccessAuthFilter(true, true, verifier, appUserService);

        Path tempLog = Files.createTempFile("m1-chat-logs", ".log");
        Files.writeString(tempLog, "2026-12-06T12:00:00Z INFO secret-host-path\n", StandardCharsets.UTF_8);

        CountDownLatch chatStarted = new CountDownLatch(1);
        CountDownLatch releaseChat = new CountDownLatch(1);
        OllamaApiClient blockingClient = new OllamaApiClient(om, "http://127.0.0.1:11434") {
            @Override
            public boolean isStreamingSupported() {
                return false;
            }

            @Override
            public tools.jackson.databind.JsonNode postChatJson(Map<String, Object> body) {
                chatStarted.countDown();
                try {
                    releaseChat.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return om.valueToTree(Map.of("message", Map.of("role", "assistant", "content", "Done")));
            }
        };

        ChatAssistantService chatService = new ChatAssistantService(
            blockingClient, om, null, null, null, null, null, null, null, "gemma4:e2b", 8192
        );
        chatService.setLogFilePath(tempLog);

        try {
            // 1. Tool schema & execution RBAC
            assertFalse(chatService.toolDefinitions(false).toString().contains("get_logs"));
            assertTrue(chatService.toolDefinitions(true).toString().contains("get_logs"));

            CurrentUser regularUser = new CurrentUser("cf-user", "alice@example.com", "Alice", AppUserEntity.ROLE_USER, "CLOUDFLARE_ACCESS");
            CurrentUser adminUser = new CurrentUser("cf-admin", "boss@example.com", "Boss", AppUserEntity.ROLE_ADMIN, "CLOUDFLARE_ACCESS");

            String deniedJson = chatService.executeTool("get_logs", Map.of(), new ArrayList<>(), List.of(), "", regularUser);
            assertTrue(deniedJson.contains("Administrator role required"), "Non-admin get_logs must be denied: " + deniedJson);

            String allowedJson = chatService.executeTool("get_logs", Map.of(), new ArrayList<>(), List.of(), "", adminUser);
            assertTrue(allowedJson.contains("secret-host-path"), "Admin get_logs should succeed: " + allowedJson);

            // 2. Per-user concurrent stream cap (USER=1, ADMIN=unbounded within global 4)
            MockMvc mvc = MockMvcBuilders.standaloneSetup(new ChatController(chatService))
                .setControllerAdvice(new GlobalApiExceptionHandler())
                .addFilters(authFilter)
                .build();

            long now = Instant.now().getEpochSecond();
            String userJwt = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
                "iss", "https://myteam.cloudflareaccess.com",
                "aud", List.of("aud-tag-1"),
                "exp", now + 300,
                "email", "alice@example.com"
            ));
            String adminJwt = signRs256Jwt("cf-k1", kp.getPrivate(), Map.of(
                "iss", "https://myteam.cloudflareaccess.com",
                "aud", List.of("aud-tag-1"),
                "exp", now + 300,
                "email", "boss@example.com"
            ));
            String reqJson = """
                {"messages":[{"role":"user","content":"hello"}],"filters":{},"topResults":[]}
                """;

            CompletableFuture<MvcResult> firstUserCall = CompletableFuture.supplyAsync(() -> {
                try {
                    return mvc.perform(post("/api/chat")
                        .header("Cf-Access-Jwt-Assertion", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqJson)).andReturn();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            assertTrue(chatStarted.await(3, TimeUnit.SECONDS), "First user chat should enter model call");

            mvc.perform(post("/api/chat")
                .header("Cf-Access-Jwt-Assertion", userJwt)
                .contentType(MediaType.APPLICATION_JSON)
                .content(reqJson))
                .andExpect(status().isTooManyRequests());

            // Admin can still open a concurrent request inside the global limit of 4
            CompletableFuture<MvcResult> adminCall = CompletableFuture.supplyAsync(() -> {
                try {
                    return mvc.perform(post("/api/chat")
                        .header("Cf-Access-Jwt-Assertion", adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqJson)).andReturn();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            releaseChat.countDown();
            assertEquals(200, firstUserCall.get(3, TimeUnit.SECONDS).getResponse().getStatus());
            assertEquals(200, adminCall.get(3, TimeUnit.SECONDS).getResponse().getStatus());
        } finally {
            Files.deleteIfExists(tempLog);
        }
    }

    @Test
    void localLoginAuthEnforcesCredentialsWhenCloudflareDisabled() throws Exception {
        LocalSessionAuthService localAuthService = new LocalSessionAuthService(true, "admin", "N011KNWS");
        CloudflareAccessAuthFilter filter = new CloudflareAccessAuthFilter(
            false,
            true,
            new CloudflareAccessJwtVerifier(om, "", ""),
            new AppUserService(null, ""),
            localAuthService
        );
        LocalAuthController authController = new LocalAuthController(localAuthService, false);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(authController, new UserProfileController())
            .setControllerAdvice(new GlobalApiExceptionHandler())
            .addFilters(new SecurityHeadersFilter(), filter)
            .build();

        // Unauthenticated API call blocked (401 loginRequired), while /api/auth/status is accessible
        mvc.perform(get("/api/me"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.loginRequired").value(true));

        mvc.perform(get("/api/auth/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.cloudflareEnabled").value(false))
            .andExpect(jsonPath("$.authRequired").value(true))
            .andExpect(jsonPath("$.authenticated").value(false))
            .andExpect(jsonPath("$.authMode").value("LOCAL_LOGIN"));

        // Bad password -> 401
        mvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"wrongpass\"}"))
            .andExpect(status().isUnauthorized());

        // Valid admin / N011KNWS -> 200 + HttpOnly PA_LOCAL_SESSION cookie
        MvcResult loginRes = mvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"N011KNWS\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("ADMIN"))
            .andExpect(jsonPath("$.authMode").value("LOCAL_LOGIN"))
            .andReturn();

        Cookie sessionCookie = loginRes.getResponse().getCookie(LocalSessionAuthService.COOKIE_NAME);
        assertNotNull(sessionCookie);
        assertTrue(sessionCookie.isHttpOnly());

        // Cookie authenticates /api/me and updates /api/auth/status
        mvc.perform(get("/api/me").cookie(sessionCookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.userId").value("local-admin"))
            .andExpect(jsonPath("$.role").value("ADMIN"))
            .andExpect(jsonPath("$.authMode").value("LOCAL_LOGIN"));

        mvc.perform(get("/api/auth/status").cookie(sessionCookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.authenticated").value(true));

        // HTTP Basic Auth works too
        String basicToken = Base64.getEncoder().encodeToString("admin:N011KNWS".getBytes(StandardCharsets.UTF_8));
        mvc.perform(get("/api/me").header("Authorization", "Basic " + basicToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.authMode").value("LOCAL_LOGIN"));

        // Logout invalidates session token
        mvc.perform(post("/api/auth/logout").cookie(sessionCookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.loggedOut").value(true));

        mvc.perform(get("/api/me").cookie(sessionCookie))
            .andExpect(status().isUnauthorized());
    }
}
