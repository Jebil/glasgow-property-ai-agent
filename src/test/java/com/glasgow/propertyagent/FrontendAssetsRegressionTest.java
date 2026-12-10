package com.glasgow.propertyagent;

import com.glasgow.propertyagent.controller.PropertyAgentController;
import com.glasgow.propertyagent.entity.IndexedPropertyEntity;
import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.model.RankedPropertyResponse;
import com.glasgow.propertyagent.model.SearchFilterRequest;
import com.glasgow.propertyagent.repository.IndexedPropertyRepository;
import com.glasgow.propertyagent.service.ai.OllamaAgentService;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.GlasgowSchoolAndAreaService;
import com.glasgow.propertyagent.service.app.HomeReportAnalyzerService;
import com.glasgow.propertyagent.service.app.OsmOverpassTransitClient;
import com.glasgow.propertyagent.service.app.PropertyMetadataCache;
import com.glasgow.propertyagent.service.app.StationCommuteService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class FrontendAssetsRegressionTest {

    private static final Set<String> NON_CSS_ALPINE_STRING_LITERALS = Set.of(
        "ALL", "Cat", "FAILED", "HIDDEN", "HIGH", "LIST", "MAP",
        "MEDIUM", "MUST_HAVE", "NICE_TO_HAVE", "SHORTLISTED", "SPLIT",
        "TOP_TIER", "assistant", "cp.", "filters.", "item.", "llmStatus",
        "m.", "mapLayers", "prop.", "res.", "scrapeJob", "selectedProperty"
    );

    @Test
    void tailwindBundleHasNoSelectorlessRulesCorrectGradientCascadeAndCoversAllIndexClasses() throws Exception {
        String css = Files.readString(Path.of("src/main/resources/static/vendor/tailwind.min.css"));
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));

        // 1. Every rule line must have a selector (no lines starting with '{')
        List<String> lines = css.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            assertFalse(trimmed.startsWith("{"),
                "Selectorless CSS rule at line " + (i + 1) + ": " + trimmed);
        }

        // 2. .via-* rules must appear BEFORE .to-* rules so gradient end stops are not overwritten
        int viaCyan = css.indexOf(".via-cyan-400{");
        int viaSlate = css.indexOf(".via-slate-50{");
        int toEmerald = css.indexOf(".to-emerald-400{");
        int toIndigo = css.indexOf(".to-indigo-50\\/80{");
        assertTrue(viaCyan >= 0 && viaSlate >= 0 && toEmerald >= 0 && toIndigo >= 0);
        assertTrue(viaCyan < toEmerald && viaCyan < toIndigo, ".via-cyan-400 must precede .to-* rules");
        assertTrue(viaSlate < toEmerald && viaSlate < toIndigo, ".via-slate-50 must precede .to-* rules");

        // 3. Extract static class="..." tokens and single-quoted string literals inside :class="..."
        Set<String> tokens = new LinkedHashSet<>();
        Matcher staticMatcher = Pattern.compile("(?<![:\\w-])class=\"([^\"]*)\"").matcher(html);
        while (staticMatcher.find()) {
            for (String tok : staticMatcher.group(1).split("\\s+")) {
                if (tok.matches("[A-Za-z0-9:/\\.\\[\\]%_\\-#]+")) {
                    tokens.add(tok);
                }
            }
        }
        Matcher dynMatcher = Pattern.compile(":class=\"([^\"]*)\"").matcher(html);
        while (dynMatcher.find()) {
            Matcher litMatcher = Pattern.compile("'([^']*)'").matcher(dynMatcher.group(1));
            while (litMatcher.find()) {
                for (String tok : litMatcher.group(1).split("\\s+")) {
                    if (tok.matches("[A-Za-z0-9:/\\.\\[\\]%_\\-#]+") && !NON_CSS_ALPINE_STRING_LITERALS.contains(tok)) {
                        tokens.add(tok);
                    }
                }
            }
        }

        List<String> missing = new ArrayList<>();
        for (String tok : tokens) {
            if (tok.startsWith("ai-chat") || "assistant".equals(tok)) continue;
            String escaped = "." + tok.replaceAll("([:/\\.\\[\\]%(),#])", "\\\\$1");
            if (!css.contains(escaped)) {
                missing.add(tok);
            }
        }
        assertTrue(missing.isEmpty(), "Missing Tailwind classes in vendor/tailwind.min.css: " + missing);
    }

    @Test
    void offlinePlaceholderAndHtmlAccessibilityAndModalSafeguardsExist() throws Exception {
        Path placeholder = Path.of("src/main/resources/static/img/placeholder.svg");
        assertTrue(Files.exists(placeholder), "Offline SVG placeholder must exist");

        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        assertFalse(html.contains("/placeholder.jpg"), "Broken /placeholder.jpg reference must be removed from index.html");
        assertFalse(html.contains("@keydown.enter.prevent=\"if (!$event.shiftKey)"), "Shift+Enter must not be blocked by .prevent");
        assertTrue(html.contains("z-[70]"), "Modals must sit above chat assistant (z-60)");
        assertTrue(html.contains("role=\"dialog\"") && html.contains("aria-modal=\"true\""), "Modals must expose dialog ARIA attributes");
        assertTrue(html.contains("class=\"sr-only\""), "Home Report file input must be sr-only for keyboard access");
    }

    @Test
    void inspectPropertyReturnsHydratedRankedResponseWithWorkflowAndDetailTexts() {
        ObjectMapper om = new ObjectMapper();
        StationCommuteService stationService = new StationCommuteService(new OsmOverpassTransitClient(om), om);
        GlasgowSchoolAndAreaService schoolService = new GlasgowSchoolAndAreaService(om);
        OllamaAgentService ollamaAgent = new OllamaAgentService(om, null, "http://127.0.0.1:1", "gemma4:E2B", "gemma4:E2B");
        BuyerWorkflowService workflowService = new BuyerWorkflowService();
        HomeReportAnalyzerService hrService = new HomeReportAnalyzerService(om, null, "gemma4:E2B");

        IndexedPropertyEntity entity = new IndexedPropertyEntity();
        entity.setListingId("RM-INSPECT-1");
        entity.setTitle("4 Bed Detached — Rutherglen");
        entity.setAddress("24 Buchanan Drive, Rutherglen, G73 3AA");
        entity.setPropertyType("Detached");
        entity.setPriceGbp(395_000);
        entity.setPriceQualifier("Offers Over");
        entity.setBedrooms(4);
        entity.setLatitude(55.8285);
        entity.setLongitude(-4.2130);
        entity.setRightmoveUrl("https://www.rightmove.co.uk/properties/999001");
        entity.setThumbnailUrl("/property-media/RM-INSPECT-1/photo-01-thumb.jpg");
        entity.setAllImagesJson("[\"/property-media/RM-INSPECT-1/photo-01.jpg\"]");
        entity.setAllFloorplansJson("[\"/property-media/RM-INSPECT-1/floorplan-01.png\"]");
        entity.setNearestStationName("Rutherglen");
        entity.setDistanceToStationMiles(0.35);
        entity.setRawDescription("Spacious detached villa with downstairs WC and rear garden.");
        entity.setLlmResponseLog("=== VERIFIED LLM VISION NOTES ===\nDriveway for 2 cars.");
        entity.setIndexedAt(Instant.now());

        workflowService.updateWorkflow(
            "RM-INSPECT-1",
            new BuyerWorkflowService.WorkflowUpdateRequest(
                true,
                false,
                "BOOKED",
                "Viewing confirmed for Saturday 11am",
                null,
                null,
                null
            )
        );

        IndexedPropertyRepository repoStub = (IndexedPropertyRepository) Proxy.newProxyInstance(
            IndexedPropertyRepository.class.getClassLoader(),
            new Class<?>[]{IndexedPropertyRepository.class},
            (proxy, method, args) -> {
                if ("findById".equals(method.getName()) && args != null && args.length == 1) {
                    return "RM-INSPECT-1".equals(args[0]) ? Optional.of(entity) : Optional.empty();
                }
                return null;
            }
        );

        PropertyAgentController controller = new PropertyAgentController(
            repoStub, stationService, ollamaAgent, null, null, new PropertyMetadataCache(),
            workflowService, hrService, schoolService, om, null
        );

        ResponseEntity<RankedPropertyResponse> missing = controller.inspectProperty("RM-UNKNOWN", null);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

        SearchFilterRequest filterReq = new SearchFilterRequest(
            "Glasgow Central", 15.0, List.of("Detached"), List.of("Train"),
            2, 450_000, 3, 45, false, false, List.of(), "rightmove", false
        );
        ResponseEntity<RankedPropertyResponse> found = controller.inspectProperty("RM-INSPECT-1", filterReq);
        assertEquals(HttpStatus.OK, found.getStatusCode());
        RankedPropertyResponse body = found.getBody();
        assertNotNull(body);
        assertEquals("RM-INSPECT-1", body.listingId());
        assertEquals(entity.getRawDescription(), body.rawDescription());
        assertEquals(entity.getLlmResponseLog(), body.llmResponseLog());
        assertNotNull(body.costBreakdown());
        assertNotNull(body.stationProfile());
        assertEquals(List.of("/property-media/RM-INSPECT-1/photo-01.jpg"), body.allImageUrls());
        assertEquals(List.of("/property-media/RM-INSPECT-1/floorplan-01.png"), body.allFloorplanUrls());
        BuyerWorkflowState wf = body.workflow();
        assertNotNull(wf);
        assertTrue(wf.shortlisted());
        assertEquals("BOOKED", wf.viewingStatus());
        assertEquals("Viewing confirmed for Saturday 11am", wf.viewingNotes());
    }

    @Test
    void batch8FrontendUxSafeguardsExist() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        String chatJs = Files.readString(Path.of("src/main/resources/static/js/chat.js"));
        String mapJs = Files.readString(Path.of("src/main/resources/static/js/map.js"));
        String workflowJs = Files.readString(Path.of("src/main/resources/static/js/workflow.js"));
        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String stateJs = Files.readString(Path.of("src/main/resources/static/js/state.js"));

        assertTrue(html.contains("<option value=\"BOOKED\">"), "Viewing status select must use static options for reliable initial selection");
        assertTrue(html.contains("<textarea rows=\"2\" x-model=\"hrRawText\""), "Home Report paste box must be a multi-line textarea");
        assertTrue(html.contains("scrapeJob.state === 'CANCELLED'"), "Global status strip must explicitly render CANCELLED job state");
        assertTrue(html.contains("missedMustHavesCount(prop)"), "Property cards must render Must-Have compliance/miss badges");
        assertTrue(html.contains("toggleMessageDetails(m)"), "Chat message details toggle must use per-message tri-state helper");
        assertTrue(html.contains("scoreBadgeClass(mapPreviewProperty.overallScore)"), "Map preview pill must bind dynamic score color");
        assertTrue(html.contains("x-model.number=\"filters.maxUpfrontCashGbp\"") && html.contains("@input=\"triggerRanker(650)\""),
            "Upfront cash input debounce must be raised to 650ms");

        assertTrue(chatJs.contains("this.chatMessages.slice(-20)"), "Chat requests must slice history to last 20 messages");
        assertTrue(chatJs.contains("isMessageDetailsVisible(m)"), "chat.js must expose tri-state isMessageDetailsVisible helper");
        assertTrue(stateJs.contains("showDetails: null"), "Persisted chat messages must default showDetails to null to follow global toggle");

        assertTrue(mapJs.contains("st.servedLines") && mapJs.contains("st.avgMins"),
            "Map must group ScotRail spokes by servedLines and display avgMins typical travel time");

        assertTrue(workflowJs.contains("Api.inspectProperty") && workflowJs.contains("this.showCompareModal = false"),
            "workflow.js must fallback to inspectProperty after HR update and auto-close empty compare modal");

        assertTrue(appJs.contains("cancellingJob:") && appJs.contains("fetchEmbeddingStats()") && appJs.contains("scrapeBannerClasses()"),
            "app.js must track cancellingJob, refresh embedding stats on completion, and provide CSS class helpers");
        assertTrue(appJs.contains("mobileFiltersOpen:") && appJs.contains("mobileFilterSummary()"),
            "app.js must expose mobile filter collapse state and summary helper");
    }

    @Test
    void pwaManifestIconAndMobileViewportAssetsExist() throws Exception {
        Path manifest = Path.of("src/main/resources/static/manifest.json");
        Path icon = Path.of("src/main/resources/static/img/icon.svg");
        assertTrue(Files.exists(manifest), "PWA manifest.json must exist");
        assertTrue(Files.exists(icon), "PWA app icon.svg must exist");

        String manifestJson = Files.readString(manifest);
        assertTrue(manifestJson.contains("\"display\": \"standalone\"") && manifestJson.contains("/img/icon.svg"),
            "manifest.json must declare standalone display and icon.svg");

        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        assertTrue(html.contains("/manifest.json"), "index.html must link to /manifest.json");
        assertTrue(html.contains("viewport-fit=cover"), "index.html viewport meta must include viewport-fit=cover");
    }

    @Test
    void darkModeAssetsAndToggleSafeguardsExist() throws Exception {
        Path darkCssPath = Path.of("src/main/resources/static/css/dark-mode.css");
        assertTrue(Files.exists(darkCssPath), "dark-mode.css must exist");
        String darkCss = Files.readString(darkCssPath);
        assertTrue(darkCss.contains("html.dark") && darkCss.contains(".ai-chat-panel"),
            "dark-mode.css must style html.dark and .ai-chat-panel");

        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        assertTrue(html.contains("/css/dark-mode.css"), "index.html must include /css/dark-mode.css");
        assertTrue(html.contains("glasgow_property_theme_v1"), "index.html must include FOUC prevention script");
        assertTrue(html.contains("toggleDarkMode()"), "index.html must expose dark mode toggle button");

        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String stateJs = Files.readString(Path.of("src/main/resources/static/js/state.js"));
        assertTrue(appJs.contains("darkMode:") && appJs.contains("toggleDarkMode()"),
            "app.js must define darkMode state and toggleDarkMode()");
        assertTrue(stateJs.contains("loadPersistedTheme") && stateJs.contains("savePersistedTheme"),
            "state.js must persist dark/light theme preference");
    }

    @Test
    void paginationControlsAndHelpersExist() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String stateJs = Files.readString(Path.of("src/main/resources/static/js/state.js"));

        assertTrue(html.contains("paginatedResults()"), "Leaderboard must iterate over paginatedResults()");
        assertTrue(html.contains("pageStartIndex() + index + 1"), "Leaderboard rank badges must reflect global index");
        assertTrue(html.contains("visiblePageNumbers()") && html.contains("goToPage(") && html.contains("onPageSizeChange()"),
            "index.html must expose pagination controls and page-size selector");

        assertTrue(appJs.contains("currentPage:") && appJs.contains("pageSize:")
            && appJs.contains("paginatedResults()") && appJs.contains("totalPages()")
            && appJs.contains("visiblePageNumbers()") && appJs.contains("goToPage("),
            "app.js must define pagination state and helpers");

        assertTrue(stateJs.contains("loadPersistedPageSize") && stateJs.contains("savePersistedPageSize"),
            "state.js must persist preferred page size");
    }

    @Test
    void collapsiblePanesAndPersistenceSafeguardsExist() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String stateJs = Files.readString(Path.of("src/main/resources/static/js/state.js"));

        assertTrue(html.contains("togglePane('sidebarCollapsed')"), "Desktop sidebar collapse toggle must exist");
        assertTrue(html.contains("togglePane('showCriteriaPane')"), "Criteria pane collapse toggle must exist");
        assertTrue(html.contains("togglePane('showSuggestedChips')"), "Suggested criteria accordion toggle must exist");
        assertTrue(html.contains("togglePane('showTransitSection')"), "Transit section accordion toggle must exist");
        assertTrue(html.contains("togglePane('showScrapeSection')"), "Scrape section accordion toggle must exist");
        assertTrue(html.contains("lg:col-span-12"), "Main section must expand to 12 columns when sidebar is collapsed");

        assertTrue(appJs.contains("sidebarCollapsed:") && appJs.contains("showCriteriaPane:")
            && appJs.contains("togglePane(") && appJs.contains("persistPaneState()"),
            "app.js must define collapsible pane states and toggle/persistence methods");
        assertTrue(stateJs.contains("loadPersistedPaneState") && stateJs.contains("savePersistedPaneState"),
            "state.js must persist collapsible pane preferences");
    }

    @Test
    void uxPass1AndPass2SafeguardsExist() throws Exception {
        String html = Files.readString(Path.of("src/main/resources/static/index.html"));
        String appJs = Files.readString(Path.of("src/main/resources/static/js/app.js"));
        String stateJs = Files.readString(Path.of("src/main/resources/static/js/state.js"));
        String chatJs = Files.readString(Path.of("src/main/resources/static/js/chat.js"));
        String mapJs = Files.readString(Path.of("src/main/resources/static/js/map.js"));
        String darkCss = Files.readString(Path.of("src/main/resources/static/css/dark-mode.css"));

        assertTrue(stateJs.contains("loadPersistedFilters") && stateJs.contains("savePersistedFilters"),
            "state.js must persist user search filters");
        assertTrue(appJs.contains("filteredAndSortedResults()") && appJs.contains("showToast(")
            && appJs.contains("stepModalPhoto(") && appJs.contains("activeFilterChips()")
            && appJs.contains("hasRankedOnce:") && appJs.contains("compactCards:"),
            "app.js must provide sort/filter, toasts, carousel, active filter chips, compact mode, and initial load guard");
        assertTrue(chatJs.contains("formatChatMessage("), "chat.js must safely format markdown in AI replies");
        assertTrue(mapJs.contains("hit.kind === 'station'"), "map.js must support tap-to-inspect station/subway pins");
        assertTrue(darkCss.contains("select.bg-rose-100"), "dark-mode.css must preserve priority select colors");

        assertTrue(html.contains("filteredAndSortedResults()") && html.contains("stepModalPhoto(")
            && html.contains("activeFilterChips()") && html.contains("hasRankedOnce")
            && html.contains("formatChatMessage(") && html.contains("Open Comparison"),
            "index.html must wire Pass 1 and Pass 2 UX controls");
    }
}
