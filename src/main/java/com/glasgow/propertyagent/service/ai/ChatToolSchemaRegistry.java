package com.glasgow.propertyagent.service.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registry of Ollama tool schemas and argument parsing helpers used by {@link ChatAssistantService}.
 */
public final class ChatToolSchemaRegistry {

    private static final Logger log = LoggerFactory.getLogger(ChatToolSchemaRegistry.class);

    private ChatToolSchemaRegistry() {}

    public static List<Map<String, Object>> buildToolDefinitions(
            boolean includeStationTools,
            boolean includeSqlTool,
            boolean includeScraperTools,
            boolean includeBuyerWorkflowTool,
            boolean includeWebTools) {
        return buildToolDefinitions(
            includeStationTools,
            includeSqlTool,
            includeScraperTools,
            includeBuyerWorkflowTool,
            includeWebTools,
            true
        );
    }

    public static List<Map<String, Object>> buildToolDefinitions(
            boolean includeStationTools,
            boolean includeSqlTool,
            boolean includeScraperTools,
            boolean includeBuyerWorkflowTool,
            boolean includeWebTools,
            boolean includeAdminTools) {
        List<Map<String, Object>> tools = new ArrayList<>();

        tools.add(tool("search_properties",
            "Search the LOCAL database of indexed properties for sale. Combine free-text (semantic) with numeric filters.",
            Map.of(
                "query", prop("string", "Free-text, e.g. 'south facing garden near a good primary school'"),
                "max_price", prop("integer", "Maximum price in GBP"),
                "min_price", prop("integer", "Minimum price in GBP"),
                "min_bedrooms", prop("integer", "Minimum bedrooms"),
                "property_types", Map.of("type", "array", "items", Map.of("type", "string"),
                    "description", "Any of Detached, Semi-Detached, Terraced, Bungalow, Flat"),
                "area", prop("string", "Text that must appear in the address, e.g. 'Bearsden'"),
                "limit", prop("integer", "Max results (default 8, max 15)")
            ), List.of()));

        tools.add(tool("get_property",
            "Get full details (description, station, commute, metadata) for one listing by listing_id (or index like '#1', '1', 'first').",
            Map.of("listing_id", prop("string", "Listing id (e.g. 'RM-148821473') or property index ('#1', '1') from top results")),
            List.of("listing_id")));

        tools.add(tool("get_property_evidence",
            "Retrieve the full AI vision transcript, visual notes on each photo and floorplan, heuristic reasoning, station Park & Ride details, and verification badge for a property. "
                + "Use this when the user asks WHY or HOW a feature was marked (e.g. 'why is property #1 marked with offstreet parking', 'how did you mark it as offstreet parking when property description doesn't say that', 'where is the downstairs WC'). "
                + "Pass the listing_id (e.g. 'RM-148821473') or property index (e.g. '#1', '1', 'first') from the top ranked results. NEVER ask the user for the listing_id!",
            Map.of(
                "listing_id", prop("string", "Listing ID from search_properties or index like '#1', '1' from top results"),
                "focus", prop("string", "Optional keyword or topic to prioritize in the vision transcript (e.g. 'parking', 'driveway', 'wc', 'garden', 'kitchen')")
            ),
            List.of("listing_id")));

        if (includeStationTools) {
            tools.add(tool("get_station_info",
                "Look up a Greater Glasgow ScotRail train station or SPT Subway hub: exact location/coordinates, Park & Ride status (free vs paid vs no car park), parking spaces, parking fees/operator, ORR step-free accessibility category (Cat A/B1/B2), and nearby free Park & Ride alternatives.",
                Map.of("station_name", prop("string", "Station name, e.g. 'Bridgeton', 'Paisley Gilmour Street', 'Hamilton Central', 'Shields Road'")),
                List.of("station_name")));
        }

        if (includeAdminTools) {
            tools.add(tool("get_logs",
                "Read recent application log lines (from ./logs/property-agent.log). Useful to check errors, scrape events, transit lookups, or background worker activity.",
                Map.of(
                    "lines", prop("integer", "Number of lines to return (default 80, max 250)"),
                    "filter", prop("string", "Case-insensitive substring filter, e.g. 'error', 'scrape', 'ollama', 'vision', 'parking'")
                ), List.of()));
        }

        Map<String, Object> filterProps = new LinkedHashMap<>();
        filterProps.put("maxPrice", prop("integer", "Max price GBP"));
        filterProps.put("minBedrooms", prop("integer", "Minimum bedrooms"));
        filterProps.put("radiusMiles", prop("number", "Search radius in miles from centerLocation"));
        filterProps.put("centerLocation", prop("string", "Commute target, e.g. 'Glasgow Central'"));
        filterProps.put("maxDoorToCentralCommuteMins", prop("integer", "Max door-to-target commute minutes"));
        filterProps.put("minServicesPerHour", prop("integer", "Minimum peak services per hour"));
        filterProps.put("requireFreeStationParking", prop("boolean", "Require free station Park & Ride"));
        filterProps.put("requireStepFreeCategoryA", prop("boolean", "Require step-free Category A station"));
        filterProps.put("secondCenterLocation", prop("string", "Partner B commute hub (empty string to clear dual-commuter mode)"));
        filterProps.put("maxSecondCommuteMins", prop("integer", "Max Partner B door-to-target commute minutes (5-240)"));
        filterProps.put("depositPct", prop("integer", "Mortgage deposit percentage (0-100)"));
        filterProps.put("firstTimeBuyer", prop("boolean", "First-time buyer Scottish LBTT relief"));
        filterProps.put("additionalDwelling", prop("boolean", "Additional dwelling supplement (8% ADS)"));
        filterProps.put("maxUpfrontCashGbp", prop("integer", "Maximum total upfront cash in GBP (0 = no cap)"));
        filterProps.put("offersOverPremiumPct", prop("integer", "Offers Over bidding premium percentage (-20 to 50)"));
        filterProps.put("workflowFilter", prop("string", "Buyer workflow tab: 'ALL', 'SHORTLISTED', or 'HIDDEN'"));
        filterProps.put("propertyTypes", Map.of("type", "array", "items", Map.of("type", "string"),
            "description", "Replace selected types (Detached, Semi-Detached, Terraced, Bungalow, Flat)"));
        filterProps.put("transportModes", Map.of("type", "array", "items", Map.of("type", "string"),
            "description", "Any of Train, Subway, Bus"));
        filterProps.put("addCriteria", Map.of("type", "array", "items", Map.of(
                "type", "object",
                "properties", Map.of(
                    "rule", prop("string", "Ranking rule text, e.g. 'South facing garden'"),
                    "priority", prop("string", "MUST_HAVE, HIGH, MEDIUM or NICE_TO_HAVE")),
                "required", List.of("rule")),
            "description", "Ranking criteria to add"));
        filterProps.put("clearCriteria", prop("boolean", "Remove all existing ranking criteria first"));
        tools.add(tool("apply_filters",
            "Change the filters/criteria shown in the app UI and re-run the ranking. Include only the fields to change.",
            filterProps, List.of()));

        if (includeSqlTool) {
            tools.add(tool("run_sql",
                "Run ONE read-only PostgreSQL SELECT (or WITH ... SELECT) against the full app database using the schema "
                    + "given in the system prompt. Use for aggregates, comparisons, price drops, custom filters and analytics. "
                    + "Always add LIMIT. Returns columns and rows (max 100). If it errors, fix the SQL and retry.",
                Map.of("sql", prop("string", "A single SELECT statement, no trailing semicolon")),
                List.of("sql")));
        }

        if (includeScraperTools) {
            tools.add(tool("trigger_fetch",
                "Trigger a background scrape/fetch for new property listings from Rightmove, OnTheMarket, or both portals. Results are saved into PostgreSQL.",
                Map.of(
                    "center_location", prop("string", "Target center, e.g. 'Glasgow Central' (default: 'Glasgow Central')"),
                    "radius_miles", prop("number", "Search radius in miles (default: 15.0)"),
                    "portal_provider", prop("string", "'all', 'rightmove', or 'onthemarket' (default: 'all')"),
                    "property_types", Map.of("type", "array", "items", Map.of("type", "string"), "description", "List of types (Detached, Semi-Detached, Bungalow)"),
                    "max_price", prop("integer", "Max price in GBP (0 = no cap)"),
                    "min_bedrooms", prop("integer", "Minimum bedrooms (0 = any)")
                ), List.of()));

            tools.add(tool("get_job_status",
                "Check the status of the currently running or last completed background scrape/indexing job.",
                Map.of(), List.of()));

            tools.add(tool("cancel_job",
                "Cancel the currently running background scrape job.",
                Map.of(), List.of()));
        }

        if (includeBuyerWorkflowTool) {
            tools.add(tool("update_buyer_workflow",
                "Update buyer state for a property: shortlist, hide, set viewing status ('NONE', 'BOOKED', 'VISITED', 'OFFER_PLACED'), save private notes, or update home report valuation / floor area / council tax band.",
                Map.of(
                    "listing_id", prop("string", "Target property listing_id (required)"),
                    "shortlisted", prop("boolean", "True to shortlist, false to remove from shortlist"),
                    "hidden", prop("boolean", "True to hide listing from search results"),
                    "viewing_status", prop("string", "Viewing status: 'NONE', 'BOOKED', 'VISITED', or 'OFFER_PLACED'"),
                    "notes", prop("string", "Private buyer notes on this listing"),
                    "home_report_valuation_gbp", prop("integer", "Home Report valuation in GBP"),
                    "floor_area_sqm", prop("number", "Floor area in square meters"),
                    "council_tax_band", prop("string", "Council tax band (A-H)")
                ), List.of("listing_id")));
        }

        tools.add(tool("open_property_in_ui",
            "Instruct the user's web browser to immediately open the property detail & floorplan modal for a specific listing.",
            Map.of("listing_id", prop("string", "Listing ID")),
            List.of("listing_id")));

        tools.add(tool("clear_session",
            "Clear or reset the current AI chat session and conversation history in the user interface. Use when the user asks to clear session, reset chat, start over, or forget previous conversation.",
            Map.of(), List.of()));

        if (includeWebTools) {
            tools.add(tool("web_search",
                "Search the internet (UK results) for current facts such as interest rates, LBTT/ADS rules, schools, area info.",
                Map.of("query", prop("string", "Search query")), List.of("query")));
            tools.add(tool("fetch_webpage",
                "Fetch and read the text of a public web page (use a URL returned by web_search).",
                Map.of("url", prop("string", "http(s) URL")), List.of("url")));
        }
        return tools;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseToolArguments(ObjectMapper objectMapper, JsonNode argsNode) {
        if (objectMapper == null || argsNode == null || argsNode.isMissingNode() || argsNode.isNull()) {
            return new LinkedHashMap<>();
        }
        if (argsNode.isObject()) {
            Map<String, Object> converted = objectMapper.convertValue(argsNode, Map.class);
            return converted != null ? converted : new LinkedHashMap<>();
        }
        if (argsNode.isString()) {
            String raw = argsNode.asString("").trim();
            if (!raw.isBlank()) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(raw, Map.class);
                    return parsed != null ? parsed : new LinkedHashMap<>();
                } catch (Exception e) {
                    log.debug("Failed parsing stringified tool arguments '{}': {}",
                        ChatAssistantService.truncate(raw, 120), e.getMessage());
                }
            }
        }
        return new LinkedHashMap<>();
    }

    public static Map<String, Object> tool(String name, String description, Map<String, Object> props, List<String> required) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", props);
        params.put("required", required);
        return Map.of("type", "function", "function", Map.of("name", name, "description", description, "parameters", params));
    }

    public static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }
}
