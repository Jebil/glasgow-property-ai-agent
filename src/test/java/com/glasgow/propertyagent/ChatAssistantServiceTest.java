package com.glasgow.propertyagent;

import com.glasgow.propertyagent.service.scraping.ScrapeJobStateTracker;
import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.ai.WebSearchClient;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;
import com.glasgow.propertyagent.service.app.ReadOnlySqlExecutor;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;

import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.StationProfile;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ChatAssistantServiceTest {

    private final ObjectMapper om = new ObjectMapper();

    /** Scripted fake Ollama: returns queued responses (or throws) and records every request body. */
    static class FakeOllama extends OllamaApiClient {
        final ObjectMapper om;
        final List<Object> script = new ArrayList<>();
        final List<Map<String, Object>> requests = new ArrayList<>();

        FakeOllama(ObjectMapper om) {
            super(om, "http://127.0.0.1:1");
            this.om = om;
        }

        @Override
        public JsonNode postChatJson(Map<String, Object> body) {
            requests.add(body);
            Object next = script.remove(0);
            if (next instanceof RuntimeException e) throw e;
            return om.readTree((String) next);
        }
    }

    /** Fake scraper double that records requests and avoids network / background threads. */
    static class FakeScraperService extends RightmoveScraperService {
        String lastCenter;
        double lastRadius;
        String lastProvider;
        List<String> lastPropertyTypes;
        int lastMaxPrice;
        int lastMinBedrooms;
        int callCount = 0;
        int cancelCount = 0;
        boolean accepted = true;

        FakeScraperService() {
            super(null, new ScrapeJobStateTracker(), null, null, null, null);
        }

        @Override
        public ScrapeJobStatus startBackgroundScrape(
                String centerLocation,
                double radiusMiles,
                String provider,
                List<String> propertyTypes,
                int maxPrice,
                int minBedrooms) {
            this.callCount++;
            this.lastCenter = centerLocation;
            this.lastRadius = radiusMiles;
            this.lastProvider = provider;
            this.lastPropertyTypes = propertyTypes;
            this.lastMaxPrice = maxPrice;
            this.lastMinBedrooms = minBedrooms;
            return new ScrapeJobStatus(
                accepted, accepted, "SCRAPE", "RUNNING", centerLocation, radiusMiles,
                "", 0, 0, 0, 0, 0, "", "", "", 0, 0, 0, 0, 0, 0, 100L,
                "", "", 0, accepted ? "Job started" : "Background job is already running",
                centerLocation, radiusMiles, 0, 0, List.of()
            );
        }

        @Override
        public ScrapeJobStatus getScrapeJobStatus() {
            return new ScrapeJobStatus(
                false, false, "IDLE", "FINISHED", "Glasgow Central", 15.0,
                "", 0, 0, 0, 0, 0, "", "", "", 0, 0, 0, 0, 0, 0, 100L,
                "", "", 0, "Idle", "Glasgow Central", 15.0, 0, 0, List.of()
            );
        }

        @Override
        public void cancelJob() {
            this.cancelCount++;
        }
    }

    /** JDK Dynamic Proxy based mock of JdbcTemplate to avoid ByteBuddy named pipe issues on Java 25. */
    static JdbcTemplate fakeJdbcTemplate(Map<String, Object> row) {
        Connection conn = (Connection) Proxy.newProxyInstance(
            ChatAssistantServiceTest.class.getClassLoader(),
            new Class<?>[]{Connection.class},
            (proxy, method, methodArgs) -> {
                if ("prepareStatement".equals(method.getName())) {
                    return fakePreparedStatement(row);
                }
                if ("getMetaData".equals(method.getName())) {
                    return Proxy.newProxyInstance(
                        ChatAssistantServiceTest.class.getClassLoader(),
                        new Class<?>[]{DatabaseMetaData.class},
                        (p, m, a) -> null);
                }
                return null;
            }
        );
        DataSource ds = (DataSource) Proxy.newProxyInstance(
            ChatAssistantServiceTest.class.getClassLoader(),
            new Class<?>[]{DataSource.class},
            (proxy, method, methodArgs) -> {
                if ("getConnection".equals(method.getName())) {
                    return conn;
                }
                return null;
            }
        );
        return new JdbcTemplate(ds);
    }

    private static PreparedStatement fakePreparedStatement(Map<String, Object> row) {
        return (PreparedStatement) Proxy.newProxyInstance(
            ChatAssistantServiceTest.class.getClassLoader(),
            new Class<?>[]{PreparedStatement.class},
            (proxy, method, methodArgs) -> {
                if ("executeQuery".equals(method.getName())) {
                    return fakeResultSet(row);
                }
                if ("unwrap".equals(method.getName()) && methodArgs != null && methodArgs.length == 1) {
                    Class<?> target = (Class<?>) methodArgs[0];
                    if (target.isInstance(proxy)) return proxy;
                }
                return null;
            }
        );
    }

    private static ResultSet fakeResultSet(Map<String, Object> row) {
        AtomicBoolean consumed = new AtomicBoolean(false);
        return (ResultSet) Proxy.newProxyInstance(
            ChatAssistantServiceTest.class.getClassLoader(),
            new Class<?>[]{ResultSet.class},
            (proxy, method, methodArgs) -> {
                String name = method.getName();
                if ("next".equals(name)) {
                    return consumed.compareAndSet(false, true);
                }
                if ("getString".equals(name) && methodArgs != null && methodArgs.length == 1) {
                    Object val = row.get(methodArgs[0]);
                    return val != null ? String.valueOf(val) : null;
                }
                if ("getInt".equals(name) && methodArgs != null && methodArgs.length == 1) {
                    Object val = row.get(methodArgs[0]);
                    return val instanceof Number n ? n.intValue() : 0;
                }
                if ("getDouble".equals(name) && methodArgs != null && methodArgs.length == 1) {
                    Object val = row.get(methodArgs[0]);
                    return val instanceof Number n ? n.doubleValue() : 0.0;
                }
                if ("getBoolean".equals(name) && methodArgs != null && methodArgs.length == 1) {
                    Object val = row.get(methodArgs[0]);
                    return val instanceof Boolean b ? b : false;
                }
                if ("getObject".equals(name) && methodArgs != null && methodArgs.length == 1) {
                    return row.get(methodArgs[0]);
                }
                if ("getMetaData".equals(name)) {
                    return Proxy.newProxyInstance(
                        ChatAssistantServiceTest.class.getClassLoader(),
                        new Class<?>[]{ResultSetMetaData.class},
                        (p, m, a) -> 0);
                }
                return null;
            }
        );
    }

    private ChatAssistantService service(FakeOllama fake, boolean webEnabled) {
        return new ChatAssistantService(fake, om, (JdbcTemplate) null, null, null, new WebSearchClient(webEnabled, 5000), "gemma4:E2B");
    }

    private ChatAssistantService.ChatRequest request(String userText) {
        return new ChatAssistantService.ChatRequest(
            List.of(new ChatAssistantService.ChatMessage("user", userText)),
            Map.of("maxPrice", 450000, "propertyTypes", List.of("Detached", "Semi-Detached", "Bungalow")),
            List.of(Map.of("address", "1 Test Road, Bearsden", "priceGbp", 400000, "score", 82)));
    }

    public static void main(String[] args) throws Exception {
        ChatAssistantServiceTest t = new ChatAssistantServiceTest();
        t.toolDefinitionsReflectWebSearchSetting();
        t.toolDefinitionsIncludeAllAppActionToolsWhenAvailable();
        t.applyFiltersToolSanitisesModelInput();
        t.chatLoopRunsToolThenAnswersAndSeesCurrentFilters();
        t.chatFallsBackWhenModelDoesNotSupportTools();
        t.webResultParsingAndSsrfGuard();
        t.sqlValidationAcceptsOnlySingleReadOnlySelects();
        t.runSqlToolReturnsRowsAndFeedsErrorsBackToModel();
        t.getLogsReadsFileWithOptionalFilter();
        t.getPropertyEvidenceExplainsFeaturesViaVisionLLM();
        t.triggerFetchStartsScraperAndQueuesFetchStartedAction();
        t.updateBuyerWorkflowUpdatesStateAndQueuesRefreshAction();
        t.openPropertyInUiQueuesOpenPropertyAction();
        t.clearSessionToolEmitsClearSessionAction();
        t.chatExtractsThinkingSeparatelyFromReply();
        t.chatStreamListenerEmitsStatusThinkingToolAndDoneEvents();
        t.stationInfoToolAndPropertyEvidenceExposeStationParkingAndFees();
        t.all143StationsAnd15SubwayHubsHaveExplicitConsistentParkingMetadata();
        t.getPropertyEvidencePreservesTailDrivewayPhotoAndSynthesisJsonWhenTranscriptIsLong();
        t.chatUsesConfiguredNumCtxAndPromptExplainsStationBadgesAndJsonbSql();
        System.out.println("ALL ChatAssistantServiceTest checks PASSED successfully!");
    }

    @Test
    void toolDefinitionsReflectWebSearchSetting() {
        List<String> withWeb = service(new FakeOllama(om), true).toolDefinitions().stream()
            .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name")).toList();
        List<String> noWeb = service(new FakeOllama(om), false).toolDefinitions().stream()
            .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name")).toList();
        assertTrue(withWeb.containsAll(List.of("search_properties", "get_property", "apply_filters", "web_search", "fetch_webpage")));
        assertTrue(noWeb.containsAll(List.of("search_properties", "get_property", "apply_filters")));
        assertFalse(noWeb.contains("web_search"));
        assertFalse(noWeb.contains("fetch_webpage"));
    }

    @Test
    void toolDefinitionsIncludeAllAppActionToolsWhenAvailable() {
        FakeScraperService scraper = new FakeScraperService();
        BuyerWorkflowService workflow = new BuyerWorkflowService();
        ChatAssistantService svc = new ChatAssistantService(
            new FakeOllama(om), om, (JdbcTemplate) null, null, null,
            new WebSearchClient(true, 5000), scraper, workflow, "gemma4:E2B"
        );
        List<String> toolNames = svc.toolDefinitions().stream()
            .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name")).toList();

        assertTrue(toolNames.contains("trigger_fetch"));
        assertTrue(toolNames.contains("get_job_status"));
        assertTrue(toolNames.contains("cancel_job"));
        assertTrue(toolNames.contains("update_buyer_workflow"));
        assertTrue(toolNames.contains("open_property_in_ui"));
        assertTrue(toolNames.contains("clear_session"));
        assertTrue(toolNames.contains("get_logs"));
        assertTrue(toolNames.contains("get_property_evidence"));
    }

    @Test
    void applyFiltersToolSanitisesModelInput() {
        ChatAssistantService svc = service(new FakeOllama(om), true);
        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("maxPrice", 350000);
        args.put("minBedrooms", 99);                       // out of range -> dropped
        args.put("propertyTypes", List.of("detached", "Castle"));
        args.put("evilField", "x");                         // not whitelisted -> dropped
        args.put("addCriteria", List.of(Map.of("rule", "Private driveway", "priority", "bogus")));

        String result = svc.executeTool("apply_filters", args, actions);

        assertTrue(result.contains("queued"));
        assertEquals(1, actions.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> filters = (Map<String, Object>) actions.get(0).get("filters");
        assertEquals(350000, filters.get("maxPrice"));
        assertEquals(List.of("Detached"), filters.get("propertyTypes"));
        assertFalse(filters.containsKey("minBedrooms"));
        assertFalse(filters.containsKey("evilField"));
        @SuppressWarnings("unchecked")
        List<Map<String, String>> add = (List<Map<String, String>>) actions.get(0).get("addCriteria");
        assertEquals("HIGH", add.get(0).get("priority"));

        assertTrue(svc.executeTool("apply_filters", Map.of(), new ArrayList<>()).contains("error"));
        assertTrue(svc.executeTool("no_such_tool", Map.of(), new ArrayList<>()).contains("Unknown tool"));
    }

    @Test
    void chatLoopRunsToolThenAnswersAndSeesCurrentFilters() {
        FakeOllama fake = new FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","content":"","tool_calls":[
              {"function":{"name":"apply_filters","arguments":{"maxPrice":300000,"requireFreeStationParking":true}}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"Done - I capped the price at £300k and required free station parking."}}
            """);
        ChatAssistantService svc = service(fake, true);

        ChatAssistantService.ChatResponse resp = svc.chat(request("cap my budget at 300k and I need free parking at the station"));

        assertTrue(resp.reply().contains("£300k"));
        assertEquals(1, resp.actions().size());
        assertEquals("apply_filters", resp.actions().get(0).get("type"));
        assertEquals(1, resp.toolTrace().size());
        assertEquals(2, fake.requests.size());

        // The system prompt must expose the user's current filters and top results to the model.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> firstMessages = (List<Map<String, Object>>) fake.requests.get(0).get("messages");
        String system = (String) firstMessages.get(0).get("content");
        assertTrue(system.contains("450000"));
        assertTrue(system.contains("Semi-Detached"));
        assertTrue(system.contains("1 Test Road, Bearsden"));
        assertNotNull(fake.requests.get(0).get("tools"));

        // The second request must contain the tool result message.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secondMessages = (List<Map<String, Object>>) fake.requests.get(1).get("messages");
        assertEquals("tool", secondMessages.get(secondMessages.size() - 1).get("role"));
    }

    @Test
    void chatFallsBackWhenModelDoesNotSupportTools() {
        FakeOllama fake = new FakeOllama(om);
        fake.script.add(new RuntimeException("400 Bad Request: registry.ollama.ai/library/x does not support tools"));
        fake.script.add("{\"message\":{\"role\":\"assistant\",\"content\":\"Plain answer.\"}}");

        ChatAssistantService.ChatResponse resp = service(fake, true).chat(request("hello"));

        assertTrue(resp.reply().contains("does not support tool calling"));
        assertTrue(resp.reply().endsWith("Plain answer."));
        assertNull(fake.requests.get(1).get("tools"));
    }

    @Test
    void webResultParsingAndSsrfGuard() throws Exception {
        String html = """
            <div class="result"><a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Frates&amp;rut=abc">Current <b>mortgage</b> rates</a>
            <a class="result__snippet" href="x">Rates are <b>4.5%</b> today &amp; falling</a></div>
            """;
        List<WebSearchClient.WebResult> results = WebSearchClient.parseResults(html, 5);
        assertEquals(1, results.size());
        assertEquals("https://example.com/rates", results.get(0).url());
        assertEquals("Current mortgage rates", results.get(0).title());
        assertTrue(results.get(0).snippet().contains("4.5%"));

        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("http://127.0.0.1:8080/x")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.assertPublicHttpUri(URI.create("file:///etc/passwd")));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.resolveAndValidateRedirect(
            URI.create("https://93.184.216.34/start"), "http://127.0.0.1:11434/api/tags"));
        assertThrows(IllegalArgumentException.class, () -> WebSearchClient.resolveAndValidateRedirect(
            URI.create("https://93.184.216.34/start"), "http://169.254.169.254/latest/meta-data"));
        assertEquals(URI.create("https://93.184.216.34/next"),
            WebSearchClient.resolveAndValidateRedirect(URI.create("https://93.184.216.34/start"), "/next"));
    }

    /** Fake executor: no real database, records SQL and returns canned rows. */
    static class FakeSql extends ReadOnlySqlExecutor {
        final List<String> executed = new ArrayList<>();
        FakeSql() { super(null, 100, 8000, 400); }
        @Override public boolean isAvailable() { return true; }
        @Override public String describeSchema() { return "- indexed_properties(listing_id text, price_gbp integer)  -- 3 rows\n"; }
        @Override public QueryResult execute(String rawSql) throws Exception {
            String sql = validate(rawSql);
            executed.add(sql);
            if (sql.contains("bad_column")) throw new RuntimeException("ERROR: column \"bad_column\" does not exist");
            return new QueryResult(List.of("avg_price"), List.of(List.of(312500)), false, 3);
        }
    }

    @Test
    void sqlValidationAcceptsOnlySingleReadOnlySelects() {
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("SELECT count(*) FROM indexed_properties;"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("WITH x AS (SELECT 1) SELECT * FROM x"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("select * from indexed_properties where title ilike '%delete; drop%' -- ok"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("SELECT * FROM indexed_properties WHERE address LIKE '%--%' AND title LIKE '%/*%'"));
        assertDoesNotThrow(() -> ReadOnlySqlExecutor.validate("SELECT analyzed_at, created_at FROM indexed_properties"));
        for (String bad : List.of(
                "DELETE FROM indexed_properties",
                "SELECT 1; DROP TABLE indexed_properties",
                "UPDATE indexed_properties SET price_gbp = 1",
                "SELECT pg_sleep(100)",
                "WITH d AS (DELETE FROM indexed_properties RETURNING *) SELECT * FROM d",
                "SELECT /* hidden */ 1; /* x */ INSERT INTO t VALUES (1)",
                "SELECT '--' AS a, 'x'; DROP TABLE indexed_properties; --' AS b",
                "SELECT $$DELETE FROM indexed_properties$$",
                "SELECT $tag$DROP TABLE indexed_properties$tag$",
                "SELECT 'unterminated literal FROM indexed_properties",
                "SELECT /* unclosed comment FROM indexed_properties",
                "COPY indexed_properties TO PROGRAM 'calc'",
                "SELECT pg_read_file('/etc/passwd')",
                "  ",
                "EXPLAIN ANALYZE SELECT 1")) {
            assertThrows(IllegalArgumentException.class, () -> ReadOnlySqlExecutor.validate(bad), "should reject: " + bad);
        }
    }

    @Test
    void runSqlToolReturnsRowsAndFeedsErrorsBackToModel() {
        FakeOllama fake = new FakeOllama(om);
        FakeSql sql = new FakeSql();
        ChatAssistantService svc = new ChatAssistantService(fake, om, null, null, sql, new WebSearchClient(false, 5000), "gemma4:E2B");

        assertTrue(svc.toolDefinitions().stream().anyMatch(t -> "run_sql".equals(((Map<?, ?>) t.get("function")).get("name"))));
        assertTrue(svc.buildSystemPrompt(request("x")).contains("indexed_properties(listing_id text"));

        String ok = svc.executeTool("run_sql", Map.of("sql", "SELECT avg(price_gbp) AS avg_price FROM indexed_properties"), new ArrayList<>());
        assertTrue(ok.contains("312500") && ok.contains("avg_price"));

        String rejected = svc.executeTool("run_sql", Map.of("sql", "DROP TABLE indexed_properties"), new ArrayList<>());
        assertTrue(rejected.contains("Query rejected"));
        assertEquals(1, sql.executed.size());   // the rejected statement never reached the executor

        String err = svc.executeTool("run_sql", Map.of("sql", "SELECT bad_column FROM indexed_properties"), new ArrayList<>());
        assertTrue(err.contains("SQL error") && err.contains("does not exist"));

        // Full loop: model runs SQL, then answers from the rows.
        fake.script.add("{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"function\":{\"name\":\"run_sql\",\"arguments\":{\"sql\":\"SELECT avg(price_gbp) AS avg_price FROM indexed_properties\"}}}]}}");
        fake.script.add("{\"message\":{\"role\":\"assistant\",\"content\":\"The average asking price is about £312,500.\"}}");
        ChatAssistantService.ChatResponse resp = svc.chat(request("what is the average price?"));
        assertTrue(resp.reply().contains("312,500"));
        assertTrue(resp.toolTrace().get(0).startsWith("run_sql"));
    }

    @Test
    void getLogsReadsFileWithOptionalFilter() throws Exception {
        ChatAssistantService svc = service(new FakeOllama(om), false);
        Path tempDir = Files.createTempDirectory("chat-logs-test-");
        Path logPath = tempDir.resolve("property-agent.log");
        svc.setLogFilePath(logPath);

        try {
            String testLogs = """
                2026-11-09 10:00:00 INFO Initializing service
                2026-11-09 10:01:00 ERROR Failed to connect to portal
                2026-11-09 10:02:00 INFO Scraping completed
                2026-11-09 10:03:00 WARN High memory usage
                2026-11-09 10:04:00 ERROR Database timeout on write
                """;
            Files.writeString(logPath, testLogs, StandardCharsets.UTF_8);

            String all = svc.executeTool("get_logs", Map.of("lines", 10), new ArrayList<>());
            assertTrue(all.contains("Initializing service"));
            assertTrue(all.contains("Database timeout"));

            String errorsOnly = svc.executeTool("get_logs", Map.of("lines", 10, "filter", "ERROR"), new ArrayList<>());
            assertTrue(errorsOnly.contains("Failed to connect to portal"));
            assertTrue(errorsOnly.contains("Database timeout on write"));
            assertFalse(errorsOnly.contains("Scraping completed"));
        } finally {
            Files.deleteIfExists(logPath);
            Files.deleteIfExists(tempDir);
        }
    }

    @Test
    void getPropertyEvidenceExplainsFeaturesViaVisionLLM() {
        Map<String, Object> fakeRow = new LinkedHashMap<>();
        fakeRow.put("listing_id", "RM-9901");
        fakeRow.put("title", "3 Bed Semi-Detached House");
        fakeRow.put("address", "14 Buchanan Gardens, Bearsden");
        fakeRow.put("property_type", "Semi-Detached");
        fakeRow.put("price_gbp", 340000);
        fakeRow.put("metadata_source", "VISION_LLM");
        fakeRow.put("metadata_model", "gemma4:E2B");
        fakeRow.put("analyzed_at", "2026-11-09T09:30:00Z");
        fakeRow.put("metadata_json", "{\"offStreetParking\":true,\"driveway\":true,\"downstairsWc\":true}");
        fakeRow.put("llm_response_log", "Photo 4 (front exterior) shows a private tarmac driveway for 2 cars with a dropped kerb. Floorplan shows ground floor cloakroom with WC.");
        fakeRow.put("raw_description", "Spacious family home in prime Bearsden location with private garden.");

        JdbcTemplate fakeJdbc = fakeJdbcTemplate(fakeRow);
        FakeOllama fake = new FakeOllama(om);
        ChatAssistantService svc = new ChatAssistantService(fake, om, fakeJdbc, null, null, new WebSearchClient(false, 5000), "gemma4:E2B");

        // Direct tool invocation test
        String result = svc.executeTool("get_property_evidence", Map.of("listing_id", "RM-9901"), new ArrayList<>());
        assertTrue(result.contains("VISION_LLM"));
        assertTrue(result.contains("private tarmac driveway for 2 cars"));
        assertTrue(result.contains("offStreetParking"));

        // Index resolution test: '#1' or 'property 1' resolves automatically from topResults
        List<Map<String, Object>> topList = List.of(Map.of("listingId", "RM-9901", "address", "14 Buchanan Gardens"));
        String resHash1 = svc.executeTool("get_property_evidence", Map.of("listing_id", "#1"), new ArrayList<>(), topList);
        assertTrue(resHash1.contains("VISION_LLM"));
        String resProp1 = svc.executeTool("get_property_evidence", Map.of("listing_id", "property 1"), new ArrayList<>(), topList);
        assertTrue(resProp1.contains("VISION_LLM"));
        String resAddr = svc.executeTool("get_property_evidence", Map.of("listing_id", "Buchanan Gardens"), new ArrayList<>(), topList);
        assertTrue(resAddr.contains("VISION_LLM"));

        // Missing listing_id error test
        String errMissing = svc.executeTool("get_property_evidence", Map.of(), new ArrayList<>());
        assertTrue(errMissing.contains("listing_id is required"));

        // End-to-end conversation: User asks why property #1 has offstreet parking when description doesn't say it
        fake.script.add("""
            {"message":{"role":"assistant","content":"","tool_calls":[
              {"function":{"name":"get_property_evidence","arguments":{"listing_id":"#1"}}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"Although the property description doesn't mention parking, photo 4 was analyzed by the vision model and clearly shows a private tarmac driveway for 2 cars with a dropped kerb."}}
            """);

        ChatAssistantService.ChatRequest chatReq = new ChatAssistantService.ChatRequest(
            List.of(new ChatAssistantService.ChatMessage("user", "why is property #1 marked with off-street parking?")),
            Map.of("maxPrice", 450000),
            topList
        );
        ChatAssistantService.ChatResponse resp = svc.chat(chatReq);
        assertTrue(resp.reply().contains("photo 4"));
        assertTrue(resp.reply().contains("private tarmac driveway"));
        assertEquals(1, resp.toolTrace().size());
        assertTrue(resp.toolTrace().get(0).startsWith("get_property_evidence"));
    }

    @Test
    void triggerFetchStartsScraperAndQueuesFetchStartedAction() {
        FakeScraperService fakeScraper = new FakeScraperService();
        ChatAssistantService svc = new ChatAssistantService(
            new FakeOllama(om), om, (JdbcTemplate) null, null, null,
            new WebSearchClient(false, 5000), fakeScraper, null, "gemma4:E2B"
        );

        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Object> args = Map.of(
            "center_location", "Glasgow Central",
            "radius_miles", 10.0,
            "provider", "rightmove",
            "property_types", List.of("Detached", "Semi-Detached"),
            "max_price", 400000,
            "min_bedrooms", 3
        );

        String result = svc.executeTool("trigger_fetch", args, actions);
        assertTrue(result.contains("Job started"));
        assertEquals(1, fakeScraper.callCount);
        assertEquals("Glasgow Central", fakeScraper.lastCenter);
        assertEquals(10.0, fakeScraper.lastRadius);
        assertEquals("rightmove", fakeScraper.lastProvider);
        assertEquals(List.of("Detached", "Semi-Detached"), fakeScraper.lastPropertyTypes);
        assertEquals(400000, fakeScraper.lastMaxPrice);
        assertEquals(3, fakeScraper.lastMinBedrooms);

        // Verify action emitted for UI to update banners and polling
        assertEquals(1, actions.size());
        assertEquals("fetch_started", actions.get(0).get("type"));

        // Verify get_job_status
        String statusJson = svc.executeTool("get_job_status", Map.of(), actions);
        assertTrue(statusJson.contains("FINISHED") || statusJson.contains("IDLE"));

        // Verify cancel_job
        String cancelJson = svc.executeTool("cancel_job", Map.of(), actions);
        assertTrue(cancelJson.contains("Cancellation requested"));
        assertEquals(1, fakeScraper.cancelCount);
    }

    @Test
    void updateBuyerWorkflowUpdatesStateAndQueuesRefreshAction() {
        BuyerWorkflowService workflow = new BuyerWorkflowService();
        ChatAssistantService svc = new ChatAssistantService(
            new FakeOllama(om), om, (JdbcTemplate) null, null, null,
            new WebSearchClient(false, 5000), null, workflow, "gemma4:E2B"
        );

        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("listing_id", "RM-101");
        args.put("shortlisted", true);
        args.put("viewing_status", "BOOKED");
        args.put("notes", "Viewing scheduled for Saturday 11am");
        args.put("home_report_valuation_gbp", 335000);
        args.put("council_tax_band", "F");

        String result = svc.executeTool("update_buyer_workflow", args, actions);
        assertTrue(result.contains("updated"));

        BuyerWorkflowState state = workflow.getState("RM-101");
        assertTrue(state.shortlisted());
        assertEquals("BOOKED", state.viewingStatus());
        assertEquals("Viewing scheduled for Saturday 11am", state.viewingNotes());
        assertEquals(335000, state.homeReportValuationGbp());
        assertEquals("F", state.councilTaxBand());

        assertEquals(1, actions.size());
        assertEquals("refresh_workflow", actions.get(0).get("type"));
        assertEquals("RM-101", actions.get(0).get("listingId"));
    }

    @Test
    void openPropertyInUiQueuesOpenPropertyAction() {
        ChatAssistantService svc = service(new FakeOllama(om), false);
        List<Map<String, Object>> actions = new ArrayList<>();

        String result = svc.executeTool("open_property_in_ui", Map.of("listing_id", "RM-777"), actions);
        assertTrue(result.contains("queued"));
        assertEquals(1, actions.size());
        assertEquals("open_property", actions.get(0).get("type"));
        assertEquals("RM-777", actions.get(0).get("listingId"));
    }

    @Test
    void clearSessionToolEmitsClearSessionAction() {
        ChatAssistantService svc = service(new FakeOllama(om), false);
        List<Map<String, Object>> actions = new ArrayList<>();

        String result = svc.executeTool("clear_session", Map.of(), actions);
        assertTrue(result.contains("cleared"));
        assertEquals(1, actions.size());
        assertEquals("clear_session", actions.get(0).get("type"));

        // End-to-end Ollama script test
        FakeOllama fake = new FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","content":"","tool_calls":[
              {"function":{"name":"clear_session","arguments":{}}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"I have cleared the active session. How can I help you afresh?"}}
            """);
        ChatAssistantService svcWithOllama = service(fake, false);
        ChatAssistantService.ChatResponse resp = svcWithOllama.chat(request("please clear our session and start over"));
        assertEquals(1, resp.actions().size());
        assertEquals("clear_session", resp.actions().get(0).get("type"));
        assertTrue(resp.reply().contains("cleared the active session"));
    }

    @Test
    void chatExtractsThinkingSeparatelyFromReply() {
        FakeOllama fake = new FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","content":"<think>\\nThe user wants a summary of budget and filters.\\n</think>\\nHere is your summary."}}
            """);
        ChatAssistantService svc = service(fake, false);
        ChatAssistantService.ChatResponse resp = svc.chat(request("summarise"));

        assertEquals("Here is your summary.", resp.reply());
        assertEquals("The user wants a summary of budget and filters.", resp.thinking());
    }

    @Test
    void chatStreamListenerEmitsStatusThinkingToolAndDoneEvents() {
        FakeOllama fake = new FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","thinking":"Checking budget filter first.","content":"","tool_calls":[
              {"function":{"name":"apply_filters","arguments":{"maxPrice":320000}}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"Updated maxPrice to £320,000."}}
            """);
        ChatAssistantService svc = service(fake, false);

        List<String> statuses = new ArrayList<>();
        List<String> thinkings = new ArrayList<>();
        List<String> tools = new ArrayList<>();
        List<ChatAssistantService.ChatResponse> dones = new ArrayList<>();

        ChatAssistantService.ChatResponse resp = svc.chat(request("set max price 320k"), (eventType, data) -> {
            if ("status".equals(eventType) && data instanceof Map<?, ?> m) {
                statuses.add(String.valueOf(m.get("message")));
            } else if ("thinking".equals(eventType) && data instanceof Map<?, ?> m) {
                thinkings.add(String.valueOf(m.get("thinking")));
            } else if ("tool".equals(eventType) && data instanceof Map<?, ?> m) {
                tools.add(String.valueOf(m.get("tool")));
            } else if ("done".equals(eventType) && data instanceof ChatAssistantService.ChatResponse cr) {
                dones.add(cr);
            }
        });

        assertFalse(statuses.isEmpty());
        assertEquals(List.of("Checking budget filter first."), thinkings);
        assertEquals(1, tools.size());
        assertTrue(tools.get(0).startsWith("apply_filters "));
        assertEquals(1, dones.size());
        assertEquals(resp.reply(), dones.get(0).reply());
    }

    @Test
    void stationInfoToolAndPropertyEvidenceExposeStationParkingAndFees() {
        StationCommuteService stationService = new StationCommuteService(null, om);
        Map<String, Object> fakeRow = new LinkedHashMap<>();
        fakeRow.put("listing_id", "RM-BRIDGETON-1");
        fakeRow.put("title", "4 Bed Detached House");
        fakeRow.put("address", "Springbank Crescent, Belvidere Village, Glasgow, G31 4PZ");
        fakeRow.put("property_type", "Detached");
        fakeRow.put("price_gbp", 350000);
        fakeRow.put("nearest_station_name", "Bridgeton");
        fakeRow.put("distance_to_station_miles", 0.6);
        fakeRow.put("station_free_parking", false);
        fakeRow.put("station_accessibility_category", "A");
        fakeRow.put("metadata_source", "VISION_LLM");
        fakeRow.put("metadata_model", "gemma4:E2B");
        fakeRow.put("analyzed_at", "2026-11-23T10:00:00Z");
        fakeRow.put("metadata_json", "{\"drivewayCarCapacity\":2}");
        fakeRow.put("llm_response_log", "Photo [1/1]: Modern detached house.");
        fakeRow.put("raw_description", "Modern family home in Belvidere Village.");

        ChatAssistantService svc = new ChatAssistantService(
            new FakeOllama(om), om, fakeJdbcTemplate(fakeRow), null, null,
            new WebSearchClient(false, 5000), null, null, stationService, "gemma4:E2B", 8192
        );

        assertTrue(svc.toolDefinitions().stream()
            .anyMatch(t -> "get_station_info".equals(((Map<?, ?>) t.get("function")).get("name"))));

        String bridgetonJson = svc.executeTool("get_station_info", Map.of("station_name", "Bridgeton"), new ArrayList<>());
        assertTrue(bridgetonJson.contains("NO_STATION_CAR_PARK"));
        assertTrue(bridgetonJson.contains("\"parkAndRideSpaces\":0"));
        assertTrue(bridgetonJson.contains("55.8492"));
        assertTrue(bridgetonJson.contains("Category C"));
        assertTrue(bridgetonJson.contains("G40 1BN"));
        assertTrue(bridgetonJson.contains("CRS: BDG"));
        assertTrue(bridgetonJson.contains("Shettleston"));
        assertTrue(bridgetonJson.contains("Cambuslang"));
        assertTrue(bridgetonJson.contains("\"nearestPaidParking\""));
        assertTrue(bridgetonJson.contains("\"nearbyPaidCarParks\""));
        assertTrue(bridgetonJson.contains("Morrisons Barrack Street"));
        assertTrue(bridgetonJson.contains("Duke Street Multi-Storey"));
        assertTrue(bridgetonJson.contains("\"googleMapsParkingSearchUrl\""));
        assertTrue(bridgetonJson.contains("google.com/maps/search/?api=1&query=paid+parking+near+"));

        String argyleJson = svc.executeTool("get_station_info", Map.of("station_name", "Argyle Street"), new ArrayList<>());
        assertTrue(argyleJson.contains("NO_STATION_CAR_PARK"));
        assertTrue(argyleJson.contains("\"nearbyPaidCarParks\""));
        assertTrue(argyleJson.contains("Q-Park") || argyleJson.contains("NCP"));
        assertTrue(argyleJson.contains("\"googleMapsParkingSearchUrl\""));

        String bishopbriggsJson = svc.executeTool("get_station_info", Map.of("station_name", "Bishopbriggs"), new ArrayList<>());
        assertTrue(bishopbriggsJson.contains("Kenmure Drive"));
        assertTrue(bishopbriggsJson.contains("G64 2RJ"));

        String exhibitionJson = svc.executeTool("get_station_info", Map.of("station_name", "Exhibition Centre"), new ArrayList<>());
        assertTrue(exhibitionJson.contains("SEC"));
        assertTrue(exhibitionJson.contains("G3 8GS"));

        String partickJson = svc.executeTool("get_station_info", Map.of("station_name", "Partick"), new ArrayList<>());
        assertTrue(partickJson.contains("Morrisons Partick"));
        assertTrue(partickJson.contains("G11 6BB"));

        assertEquals("", stationService.resolveStation("Cambuslang").nearestPaidParking());
        assertEquals("", stationService.resolveStation("Rutherglen").nearestPaidParking());

        String stEnochJson = svc.executeTool("get_station_info", Map.of("station_name", "St Enoch Subway"), new ArrayList<>());
        assertTrue(stEnochJson.contains("SPT_SUBWAY"));
        assertTrue(stEnochJson.contains("\"nearbyPaidCarParks\""));
        assertTrue(stEnochJson.contains("Q-Park") || stEnochJson.contains("St Enoch Centre"));
        assertTrue(stEnochJson.contains("\"googleMapsParkingSearchUrl\""));

        String cambuslangJson = svc.executeTool("get_station_info", Map.of("station_name", "Cambuslang"), new ArrayList<>());
        assertTrue(cambuslangJson.contains("FREE_PARK_AND_RIDE"));
        assertTrue(cambuslangJson.contains("\"parkAndRideSpaces\":256"));
        assertTrue(cambuslangJson.contains("Bridge Street"));
        assertTrue(cambuslangJson.contains("G72 7EA"));
        assertTrue(cambuslangJson.contains("CRS: CBL"));

        String bellshillJson = svc.executeTool("get_station_info", Map.of("station_name", "Bellshill"), new ArrayList<>());
        assertTrue(bellshillJson.contains("FREE_PARK_AND_RIDE"));
        assertTrue(bellshillJson.contains("\"parkAndRideSpaces\":177"));
        assertTrue(bellshillJson.contains("Rooney Way"));
        assertTrue(bellshillJson.contains("ML4 1BF"));
        assertTrue(bellshillJson.contains("CRS: BLH"));

        String garrowhillJson = svc.executeTool("get_station_info", Map.of("station_name", "Garrowhill"), new ArrayList<>());
        assertTrue(garrowhillJson.contains("NO_STATION_CAR_PARK"));
        assertTrue(garrowhillJson.contains("\"parkAndRideSpaces\":0"));
        assertTrue(garrowhillJson.contains("G69 1AA"));
        assertTrue(garrowhillJson.contains("CRS: GAR"));

        String rutherglenJson = svc.executeTool("get_station_info", Map.of("station_name", "Rutherglen"), new ArrayList<>());
        assertTrue(rutherglenJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(rutherglenJson.contains("\"parkAndRideSpaces\":104"));
        assertTrue(rutherglenJson.contains("£1.20/day"));
        assertTrue(rutherglenJson.contains("Regent Drive"));
        assertTrue(rutherglenJson.contains("G73 1BH"));
        assertTrue(rutherglenJson.contains("30811"));
        assertTrue(rutherglenJson.contains("CRS: RUT"));

        String paisleyJson = svc.executeTool("get_station_info", Map.of("station_name", "Paisley Gilmour Street"), new ArrayList<>());
        assertTrue(paisleyJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(paisleyJson.contains("\"parkAndRideSpaces\":75"));
        assertTrue(paisleyJson.contains("£3.00/day"));
        assertTrue(paisleyJson.contains("Old Sneddon Street"));
        assertTrue(paisleyJson.contains("PA1 1BS"));
        assertTrue(paisleyJson.contains("CRS: PYG"));
        assertTrue(paisleyJson.contains("ScotRail"));

        String hamiltonJson = svc.executeTool("get_station_info", Map.of("station_name", "Hamilton Central"), new ArrayList<>());
        assertTrue(hamiltonJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(hamiltonJson.contains("£6.50/day"));
        assertTrue(hamiltonJson.contains("Duke Street"));
        assertTrue(hamiltonJson.contains("ML3 7DT"));
        assertTrue(hamiltonJson.contains("CRS: HNC"));
        assertTrue(hamiltonJson.contains("South Lanarkshire Council"));

        String motherwellJson = svc.executeTool("get_station_info", Map.of("station_name", "Motherwell"), new ArrayList<>());
        assertTrue(motherwellJson.contains("FREE_PARK_AND_RIDE"));
        assertTrue(motherwellJson.contains("ML1 1BL"));
        assertTrue(motherwellJson.contains("North Lanarkshire Council"));
        assertTrue(motherwellJson.contains("CRS: MTH"));

        String hairmyresJson = svc.executeTool("get_station_info", Map.of("station_name", "Hairmyres"), new ArrayList<>());
        assertTrue(hairmyresJson.contains("FREE_PARK_AND_RIDE"));
        assertTrue(hairmyresJson.contains("\"parkAndRideSpaces\":518"));
        assertTrue(hairmyresJson.contains("Redwood Drive"));
        assertTrue(hairmyresJson.contains("G74 5QG"));
        assertTrue(hairmyresJson.contains("CRS: HMY"));

        String gourockJson = svc.executeTool("get_station_info", Map.of("station_name", "Gourock"), new ArrayList<>());
        assertTrue(gourockJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(gourockJson.contains("£3.00/day"));
        assertTrue(gourockJson.contains("PA19 1QR"));

        String airdrieJson = svc.executeTool("get_station_info", Map.of("station_name", "Airdrie"), new ArrayList<>());
        assertTrue(airdrieJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(airdrieJson.contains("£1.50/day"));
        assertTrue(airdrieJson.contains("ML6 9EX"));

        String westertonJson = svc.executeTool("get_station_info", Map.of("station_name", "Westerton"), new ArrayList<>());
        assertTrue(westertonJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(westertonJson.contains("G61 1PA"));

        String helensburghJson = svc.executeTool("get_station_info", Map.of("station_name", "Helensburgh Central"), new ArrayList<>());
        assertTrue(helensburghJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(helensburghJson.contains("£3.00/day"));
        assertTrue(helensburghJson.contains("G84 7QF"));

        String greenockWestJson = svc.executeTool("get_station_info", Map.of("station_name", "Greenock West"), new ArrayList<>());
        assertTrue(greenockWestJson.contains("PAID_STATION_CAR_PARK"));
        assertTrue(greenockWestJson.contains("£2.00/day"));
        assertTrue(greenockWestJson.contains("PA15 1TE"));

        Map<String, String> verifiedFreeStations = Map.of(
            "Port Glasgow", "PA14 5JN",
            "Hawkhead", "PA2 7BB",
            "Jordanhill", "G13 1QL",
            "Drumry", "G81 2PJ",
            "Clarkston", "G76 8NE"
        );
        for (Map.Entry<String, String> e : verifiedFreeStations.entrySet()) {
            String freeJson = svc.executeTool("get_station_info", Map.of("station_name", e.getKey()), new ArrayList<>());
            assertTrue(freeJson.contains("FREE_PARK_AND_RIDE"), "Expected FREE_PARK_AND_RIDE for " + e.getKey());
            assertTrue(freeJson.contains(e.getValue()), "Expected postcode " + e.getValue() + " for " + e.getKey());
        }

        for (String noParkStation : List.of("Bishopbriggs", "Cathcart", "Springburn")) {
            String noParkJson = svc.executeTool("get_station_info", Map.of("station_name", noParkStation), new ArrayList<>());
            assertTrue(noParkJson.contains("NO_STATION_CAR_PARK"), "Expected NO_STATION_CAR_PARK for " + noParkStation);
            assertTrue(noParkJson.contains("\"parkAndRideSpaces\":0"), "Expected 0 spaces for " + noParkStation);
        }

        String shieldsJson = svc.executeTool("get_station_info", Map.of("station_name", "Shields Road"), new ArrayList<>());
        assertTrue(shieldsJson.contains("SPT_SUBWAY"));
        assertTrue(shieldsJson.contains("360 Scotland Street"));
        assertTrue(shieldsJson.contains("G5 8QF"));
        assertTrue(shieldsJson.contains("£8.15/day"));
        assertTrue(shieldsJson.contains("£4.75"));

        String evidenceJson = svc.executeTool(
            "get_property_evidence",
            Map.of("listing_id", "#1"),
            new ArrayList<>(),
            List.of(Map.of("listingId", "RM-BRIDGETON-1", "address", "Springbank Crescent"))
        );
        assertTrue(evidenceJson.contains("stationParkingProfile"));
        assertTrue(evidenceJson.contains("Bridgeton"));
        assertTrue(evidenceJson.contains("NO_STATION_CAR_PARK"));
        assertTrue(evidenceJson.contains("G40 1BN"));
    }

    @Test
    void getPropertyEvidencePreservesTailDrivewayPhotoAndSynthesisJsonWhenTranscriptIsLong() {
        StringBuilder transcript = new StringBuilder();
        transcript.append("=== PER-IMAGE VISION LLM RESPONSES (gemma4:E2B, think=false) ===\n");
        transcript.append("Floorplan [1/34] (floorplan-01.png): Ground floor hall, WC, lounge, kitchen/diner.\n");
        for (int i = 2; i <= 32; i++) {
            transcript.append("Photo [").append(i).append("/34] (photo-").append(i).append(".jpg): ")
                .append("Spacious internal room with neutral painted walls, double glazing, radiator, carpeted flooring, and modern recessed lighting throughout the living space. ")
                .append("This room comfortably accommodates standard family furniture with good natural light from the large window.\n");
        }
        transcript.append("Photo [33/34] (photo-30.jpg): Rear and side exterior featuring a gravel driveway for 2 cars and timber boundary fence.\n");
        transcript.append("Photo [34/34] (photo-31.jpg): Slate-tiled roof extension.\n\n");
        transcript.append("=== FINAL SYNTHESIZED LLM JSON (gemma4:E2B) ===\n");
        transcript.append("{\"hasDownstairsWc\":true,\"drivewayCarCapacity\":2,\"garageType\":\"None\"}");

        assertTrue(transcript.length() > 8000);

        Map<String, Object> fakeRow = new LinkedHashMap<>();
        fakeRow.put("listing_id", "RM-92072379");
        fakeRow.put("title", "4 Bed Detached");
        fakeRow.put("address", "12 Sample Drive");
        fakeRow.put("property_type", "Detached");
        fakeRow.put("price_gbp", 410000);
        fakeRow.put("metadata_source", "VISION_LLM");
        fakeRow.put("metadata_model", "gemma4:E2B");
        fakeRow.put("analyzed_at", "2026-11-23T10:49:58Z");
        fakeRow.put("metadata_json", "{\"drivewayCarCapacity\":2}");
        fakeRow.put("llm_response_log", transcript.toString());
        fakeRow.put("raw_description", "Modern family home.");

        FakeOllama fake = new FakeOllama(om);
        fake.script.add("""
            {"message":{"role":"assistant","content":"","tool_calls":[
              {"function":{"name":"get_property_evidence","arguments":{"listing_id":"#1"}}}]}}
            """);
        fake.script.add("""
            {"message":{"role":"assistant","content":"Photo 33 shows a gravel driveway for 2 cars."}}
            """);

        ChatAssistantService svc = new ChatAssistantService(
            fake, om, fakeJdbcTemplate(fakeRow), null, null, new WebSearchClient(false, 5000), "gemma4:E2B"
        );

        String focused = ChatAssistantService.extractFocusedTranscript(transcript.toString(), "why does it say driveway parking", 6000);
        assertTrue(focused.length() <= 6000);
        assertTrue(focused.contains("Photo [33/34]"));
        assertTrue(focused.contains("gravel driveway for 2 cars"));
        assertTrue(focused.contains("=== FINAL SYNTHESIZED LLM JSON (gemma4:E2B) ==="));
        assertTrue(focused.contains("\"drivewayCarCapacity\":2"));

        ChatAssistantService.ChatResponse resp = svc.chat(new ChatAssistantService.ChatRequest(
            List.of(new ChatAssistantService.ChatMessage("user", "why does property #1 say driveway parking?")),
            Map.of("maxPrice", 450000),
            List.of(Map.of("listingId", "RM-92072379", "address", "12 Sample Drive"))
        ));
        assertTrue(resp.reply().contains("gravel driveway"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secondMsgs = (List<Map<String, Object>>) fake.requests.get(1).get("messages");
        String toolPayload = String.valueOf(secondMsgs.get(secondMsgs.size() - 1).get("content"));
        assertTrue(toolPayload.contains("gravel driveway for 2 cars"));
        assertTrue(toolPayload.contains("FINAL SYNTHESIZED LLM JSON"));
    }

    @Test
    void chatUsesConfiguredNumCtxAndPromptExplainsStationBadgesAndJsonbSql() {
        FakeOllama fakeDefault = new FakeOllama(om);
        fakeDefault.script.add("{\"message\":{\"role\":\"assistant\",\"content\":\"Ok.\"}}");
        ChatAssistantService defaultSvc = service(fakeDefault, true);
        defaultSvc.chat(request("hi"));
        @SuppressWarnings("unchecked")
        Map<String, Object> optsDefault = (Map<String, Object>) fakeDefault.requests.get(0).get("options");
        assertEquals(8192, optsDefault.get("num_ctx"));

        FakeOllama fakeCustom = new FakeOllama(om);
        fakeCustom.script.add("{\"message\":{\"role\":\"assistant\",\"content\":\"Ok.\"}}");
        ChatAssistantService customSvc = new ChatAssistantService(
            fakeCustom, om, (JdbcTemplate) null, null, new FakeSql(),
            new WebSearchClient(true, 5000), null, null, new StationCommuteService(null, om),
            "gemma4:E2B", 12288
        );
        customSvc.chat(request("hi"));
        @SuppressWarnings("unchecked")
        Map<String, Object> optsCustom = (Map<String, Object>) fakeCustom.requests.get(0).get("options");
        assertEquals(12288, optsCustom.get("num_ctx"));

        String prompt = customSvc.buildSystemPrompt(new ChatAssistantService.ChatRequest(
            List.of(new ChatAssistantService.ChatMessage("user", "explain paid parking")),
            Map.of("maxPrice", 450000),
            List.of(Map.of(
                "listingId", "RM-1",
                "address", "Springbank Crescent",
                "priceGbp", 350000,
                "type", "Detached",
                "score", 96,
                "doorToTargetMins", 12,
                "station", "Bridgeton",
                "stationFreeParking", false,
                "stationParkingSpaces", 0,
                "stationAccessibilityCategory", "A"
            ))
        ));
        assertTrue(prompt.contains("Paid Parking (<Station>) • Cat A"));
        assertTrue(prompt.contains("get_station_info"));
        assertTrue(prompt.contains("metadata_json::jsonb"));
        assertTrue(prompt.contains("No station car park, Cat A"));
    }

    @Test
    void all143StationsAnd15SubwayHubsHaveExplicitConsistentParkingMetadata() throws Exception {
        JsonNode root;
        try (InputStream is = StationCommuteService.class.getResourceAsStream("/data/glasgow-transit-network.json")) {
            assertNotNull(is, "Missing /data/glasgow-transit-network.json");
            root = om.readTree(is);
        }
        JsonNode scotrailNodes = root.path("scotrailStations");
        JsonNode subwayNodes = root.path("subwayHubs");
        JsonNode paidCarParkNodes = root.path("publicPaidCarParks");
        assertEquals(143, scotrailNodes.size());
        assertEquals(15, subwayNodes.size());
        assertTrue(paidCarParkNodes.size() >= 50, "Expected >=50 publicPaidCarParks, got " + paidCarParkNodes.size());

        StationCommuteService stationService = new StationCommuteService(null, om);
        Pattern ukPostcodePattern = Pattern.compile(".*\\b[A-Z]{1,2}[0-9][0-9A-Z]? [0-9][A-Z]{2}\\b.*");

        for (JsonNode cpNode : paidCarParkNodes) {
            String cpName = cpNode.path("name").asString("");
            String cpOp = cpNode.path("operator").asString("");
            String cpAddr = cpNode.path("address").asString("");
            String cpFee = cpNode.path("feeSummary").asString("");
            double cpLat = cpNode.path("lat").asDouble(0.0);
            double cpLon = cpNode.path("lon").asDouble(0.0);
            assertFalse(cpName.isBlank(), "Paid car park name blank");
            assertFalse(cpOp.isBlank(), "Paid car park operator blank: " + cpName);
            assertTrue(ukPostcodePattern.matcher(cpAddr).matches(), "Invalid/missing UK postcode for paid car park " + cpName + ": " + cpAddr);
            assertFalse(cpFee.isBlank(), "Paid car park feeSummary blank: " + cpName);
            assertTrue(cpLat != 0.0 && cpLon != 0.0, "Missing lat/lon for paid car park: " + cpName);
        }

        Set<String> validAccessCats = Set.of("A", "B1", "B2", "B3", "C");
        int freeCount = 0;
        int paidCount = 0;
        int noCarParkCount = 0;

        for (JsonNode stNode : scotrailNodes) {
            String name = stNode.path("name").asString("");
            assertFalse(name.isBlank(), "Station name blank");
            assertFalse(stNode.path("parkingFeeSummary").asString("").isBlank(), "Missing parkingFeeSummary in JSON for " + name);
            assertFalse(stNode.path("parkingOperator").asString("").isBlank(), "Missing parkingOperator in JSON for " + name);
            assertFalse(stNode.path("parkingInfoUrl").asString("").isBlank(), "Missing parkingInfoUrl in JSON for " + name);
            String loc = stNode.path("parkingLocation").asString("");
            String fac = stNode.path("stationFacilities").asString("");
            assertFalse(loc.isBlank(), "Missing parkingLocation in JSON for " + name);
            assertTrue(ukPostcodePattern.matcher(loc).matches(), "Missing/invalid UK postcode in parkingLocation for " + name + ": " + loc);
            assertFalse(fac.isBlank(), "Missing stationFacilities in JSON for " + name);
            assertTrue(fac.contains("CRS: "), "Missing CRS code in stationFacilities for " + name + ": " + fac);

            StationProfile p = stationService.resolveStation(name);
            assertEquals(name, p.stationName());
            assertTrue(validAccessCats.contains(p.accessibilityCategory()), "Invalid ORR accessCat for " + name + ": " + p.accessibilityCategory());
            assertEquals(loc, p.parkingLocation());
            assertEquals(fac, p.stationFacilities());
            String feeLower = p.parkingFeeSummary().toLowerCase(Locale.ROOT);
            if (p.freeParkAndRide()) {
                freeCount++;
                assertTrue(p.parkAndRideSpaces() > 0, "Free P&R station must have >0 spaces: " + name);
                assertEquals("FREE_PARK_AND_RIDE", p.parkingStatus(), name);
                assertTrue(feeLower.contains("free"), "Free P&R fee summary must indicate free: " + name);
                assertEquals("", p.nearestPaidParking(), "Free P&R station must not set nearestPaidParking: " + name);
            } else if (p.parkAndRideSpaces() > 0) {
                paidCount++;
                assertEquals("PAID_STATION_CAR_PARK", p.parkingStatus(), name);
                assertFalse(p.parkingFeeSummary().isBlank(), name);
                assertFalse(p.parkingFeeSummary().startsWith("No "), "Paid station cannot say 'No ...': " + name);
                assertFalse(p.nearestFreeParkAndRide().isBlank(), "Paid station must include nearestFreeParkAndRide: " + name);
                assertEquals("", p.nearestPaidParking(), "Paid station car park must not set nearestPaidParking: " + name);
            } else {
                noCarParkCount++;
                assertEquals("NO_STATION_CAR_PARK", p.parkingStatus(), name);
                assertTrue(p.parkingFeeSummary().contains("No "), "Zero-space station fee summary should state 'No ...': " + name);
                assertFalse(p.nearestFreeParkAndRide().isBlank(), "No-car-park station must include nearestFreeParkAndRide: " + name);
                assertFalse(p.nearestPaidParking().isBlank(), "No-car-park station must include nearestPaidParking: " + name);
            }
        }
        assertEquals(70, freeCount);
        assertEquals(8, paidCount);
        assertEquals(65, noCarParkCount);

        for (JsonNode hubNode : subwayNodes) {
            String name = hubNode.path("name").asString("");
            assertFalse(name.isBlank(), "Subway hub name blank");
            assertTrue(hubNode.has("prSpaces") && hubNode.get("prSpaces").isNumber(), "Missing prSpaces for subway " + name);
            assertFalse(hubNode.path("parkingFeeSummary").asString("").isBlank(), "Missing parkingFeeSummary for subway " + name);
            assertFalse(hubNode.path("parkingOperator").asString("").isBlank(), "Missing parkingOperator for subway " + name);
            assertFalse(hubNode.path("parkingInfoUrl").asString("").isBlank(), "Missing parkingInfoUrl for subway " + name);
            String loc = hubNode.path("parkingLocation").asString("");
            String fac = hubNode.path("stationFacilities").asString("");
            assertFalse(loc.isBlank(), "Missing parkingLocation for subway " + name);
            assertTrue(ukPostcodePattern.matcher(loc).matches(), "Missing/invalid UK postcode for subway " + name + ": " + loc);
            assertFalse(fac.isBlank(), "Missing stationFacilities for subway " + name);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void chatPromptDynamicTargetContextBudgetAndPhase3ApplyFilters() {
        ChatAssistantService svc = new ChatAssistantService(
            new FakeOllama(om), om, (JdbcTemplate) null, null, null, new WebSearchClient(false, 5000), "gemma4:e2b"
        );

        // 1. System prompt reflects dynamic targetDestination & bestTransitMode (never hardcoded "to Central")
        ChatAssistantService.ChatRequest req = new ChatAssistantService.ChatRequest(
            List.of(new ChatAssistantService.ChatMessage("user", "Compare top properties")),
            Map.of("centerLocation", "Glasgow Queen Street"),
            List.of(Map.of(
                "listingId", "RM-DYN-1",
                "address", "10 Hill St, Bearsden",
                "priceGbp", 310000,
                "type", "Detached",
                "score", 89,
                "targetDestination", "Glasgow Queen Street",
                "bestTransitMode", "Bus",
                "transitStopName", "Hillfoot Cross",
                "doorToTargetMins", 22,
                "station", "Bearsden"
            ))
        );
        String prompt = svc.buildSystemPrompt(req);
        assertTrue(prompt.contains("22 mins to Glasgow Queen Street via Bus (Hillfoot Cross)"), prompt);
        assertFalse(prompt.contains("mins to Central via Bearsden"));

        // 2. Context budget pruner keeps system prompt + latest user turn + trims oldest turns cleanly
        List<Map<String, Object>> convo = new ArrayList<>();
        convo.add(Map.of("role", "system", "content", "SYS_PROMPT"));
        convo.add(Map.of("role", "user", "content", "OLD_USER_1 " + "A".repeat(6000)));
        convo.add(Map.of("role", "assistant", "content", "OLD_ASST_1 " + "B".repeat(6000)));
        convo.add(Map.of("role", "user", "content", "LATEST_USER_QUESTION"));
        convo.add(Map.of("role", "tool", "tool_name", "get_property_evidence", "content", "EVIDENCE " + "C".repeat(4000)));

        int prunedChars = ChatAssistantService.pruneConversationToBudget(convo, 8192);
        assertTrue(prunedChars <= Math.max(8_000, (8192 - 3_800) * 3));
        assertEquals("SYS_PROMPT", convo.get(0).get("content"));
        assertTrue(convo.stream().anyMatch(m -> "LATEST_USER_QUESTION".equals(m.get("content"))));
        assertFalse(convo.stream().anyMatch(m -> String.valueOf(m.get("content")).startsWith("OLD_USER_1")));

        // 3. apply_filters accepts all Phase 3 filters including negative offersOverPremiumPct
        List<Map<String, Object>> actions = new ArrayList<>();
        String applyResult = svc.executeTool("apply_filters", Map.of(
            "secondCenterLocation", "Edinburgh Waverley",
            "maxSecondCommuteMins", 50,
            "depositPct", 20,
            "firstTimeBuyer", false,
            "additionalDwelling", true,
            "maxUpfrontCashGbp", 95000,
            "offersOverPremiumPct", -5,
            "workflowFilter", "shortlisted"
        ), actions);
        assertFalse(applyResult.contains("\"error\""), applyResult);
        assertEquals(1, actions.size());
        Map<String, Object> applied = (Map<String, Object>) actions.get(0).get("filters");
        assertEquals("Edinburgh Waverley", applied.get("secondCenterLocation"));
        assertEquals(50, applied.get("maxSecondCommuteMins"));
        assertEquals(20, applied.get("depositPct"));
        assertEquals(false, applied.get("firstTimeBuyer"));
        assertEquals(true, applied.get("additionalDwelling"));
        assertEquals(95000, applied.get("maxUpfrontCashGbp"));
        assertEquals(-5, applied.get("offersOverPremiumPct"));
        assertEquals("SHORTLISTED", applied.get("workflowFilter"));
    }
}
