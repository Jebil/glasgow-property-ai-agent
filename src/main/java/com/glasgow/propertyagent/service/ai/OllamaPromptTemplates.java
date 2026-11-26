package com.glasgow.propertyagent.service.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure static prompt templates, JSON schemas, evidence formatters, and truncated-JSON repair helpers
 * extracted from {@link OllamaAgentService}.
 */
public final class OllamaPromptTemplates {

    private OllamaPromptTemplates() {}

    public static String commutePrompt(String targetLabel, String groundedDossier) {
        return """
            You are a Greater Glasgow public transport & family commuter analyst.
            Analyze the commute from this property to "%s" using ONLY the verified ScotRail, SPT Subway, OpenStreetMap/NaPTAN bus, and listing facts below.
            STRICT RULE: Never invent train times, station distances, or bus route numbers — quote ONLY the exact numbers from the Verified Transit Dossier.
            Keep your internal thinking concise and focused on comparing the trade-offs, then write a practical 4-bullet breakdown (plain text with bullet headings, max 180 words total):
            • Primary Fastest Commute: Best option, exact station/stop distance (walk vs drive), in-vehicle mins, total door-to-target mins, and peak frequency.
            • Alternative Station / Park & Ride Comparison: Compare the #1 closest station against #2/#3 nearby ScotRail or Subway Park & Ride hubs (especially if a slightly further station has faster door-to-target time, free parking spaces, or Category A lifts).
            • Bus & Disruption Backup: Nearest NaPTAN/OSM bus stop, walk time, route numbers/operator, and Subway backup.
            • Family, Pram & Estate-Agent Notes: Step-free ORR category (A vs B1/B2), parking practicality, and any local transport clues from the listing text.

            VERIFIED TRANSIT DOSSIER:
            %s
            """.formatted(targetLabel, groundedDossier);
    }

    public static String floorplanPrompt() {
        return "Inspect this UK residential floorplan and output ONLY 5 concise bullet points (max 220 words total). " +
            "STRICT RULE: Output NO report title, NO date/client header, NO executive summary, and NO step-by-step imperial-to-metric multiplication math — quote printed room dimensions directly.\n" +
            "- Rooms & Dimensions (All Floors): List each room per floor with its printed dimensions and total floor area if printed.\n" +
            "- Essential Furniture Capacity: Assess capacity for essential furniture per room (e.g. Master fits King bed + dual nightstands + wardrobe; Bedroom 2 fits Double bed + desk; Bedroom 3 fits Single/bunk only; Lounge fits 3-piece suite).\n" +
            "- Storage & Utility: Note fitted wardrobes ('W'), cupboards ('Cup'd'/'Store'), utility room, and garage (Integral/Attached/Detached).\n" +
            "- Family Layout & Garden Flow: Ground-floor WC, master en-suite, lounge location (Front/Rear/Through), direct rear garden doors, and kitchen/diner flow.\n" +
            "- Extension Verdict: One sentence on rear outward extension feasibility.";
    }

    public static String photoBatchPrompt(int count) {
        StringBuilder promptBuilder = new StringBuilder();
        promptBuilder.append("You are an expert UK residential building surveyor inspecting ").append(count).append(" sequential photos from a UK property listing.\n")
            .append("CRITICAL RULE: Disregard all loose temporary seller decor (artwork, rugs, loose staging items). Assess the space for essential furniture fit, permanent fixtures, and structural condition.\n")
            .append("For each numbered photo [1] to [").append(count).append("], write a concise 1-2 sentence surveyor assessment:\n")
            .append("- Space & Essential Furniture Fit: Identify the room. Gauge whether it comfortably fits essential furniture (e.g. King/Double bed with side clearance vs pushed against radiator/door; desk/wardrobe space; full dining/sofa setup) and detect any wide-angle lens distortion.\n")
            .append("- Permanent Fixtures & Upgrades: Detail kitchen cabinetry/worktops (solid/quartz vs laminate), bathroom suite modernity (contemporary walk-in shower/tiling vs dated fittings), fitted wardrobes, or exterior driveway surface/boundary fence security.\n")
            .append("If a photo is purely an EPC energy chart or agency logo, reply 'SKIP'.\n")
            .append("Format strictly as:\n");
        for (int i = 1; i <= count; i++) {
            promptBuilder.append("[").append(i).append("] <1-2 concise sentences on furniture fit, permanent fixtures & condition>\n");
        }
        return promptBuilder.toString();
    }

    public static String singlePhotoPrompt() {
        return "Act as an expert UK chartered property reviewer inspecting this photo. Provide a critical, expressive 2-3 sentence assessment:\n" +
            "- Room Scale & Proportions: Identify the room/space and gauge realistic room dimensions using visual anchors (e.g. bed clearance on both sides, ceiling height vs sloped attic eaves, sofa scale; flag if wide-angle lens exaggerates room depth).\n" +
            "- Storage & Built-in Features: Specifically note any fitted/built-in wardrobes (sliding/mirrored), under-stairs cupboards, pantry towers, or utility storage.\n" +
            "- Materials, Condition & Outdoor: Detail cabinetry/worktops/flooring quality and walk-in decor condition. For exteriors, evaluate garden plot size, boundary fence security, and driveway parking capacity.";
    }

    public static String synthesisPrompt(String fullEvidenceText) {
        return """
            You are a UK residential architect and chartered building surveyor.
            Using BOTH the surveyor inspection notes from all downloaded floorplans/photos and the listing description below,
            extract structured JSON metadata.
            CRITICAL EVALUATION GUIDELINES:
            - Focus on permanent fixtures, capital improvements, structural layouts, and raw usable floor space. Disregard loose seller staging decor (artwork, rugs, loose staging items).
            - In 'extractedHighlights', prioritize:
              • Room Sizing & Essential Furniture Capacity (e.g. 'Master bedroom fits King bed + bedside tables (14m²)', 'True double bedrooms with wardrobe clearance', 'Lounge comfortably fits 3-piece suite', 'Box room / nursery / home office', 'Total floor area approx 1,100 sq ft')
              • Permanent Fixture Quality & Upgrades (e.g. 'Contemporary fitted kitchen with quartz worktops', 'Modern walk-in shower room', 'Fully tiled luxury bathroom suite', 'New gas central heating radiators')
              • Built-in Storage (e.g. 'Integrated wardrobes in bedrooms', 'Under-stairs storage cupboard', 'Dedicated utility room', 'Walk-in pantry')
              • Grounds & Exterior Layout (e.g. 'Enclosed child-safe garden', 'Monoblock driveway for 2+ cars', 'Direct French doors to rear patio')
            Return ONLY valid JSON matching these fields:
            {
              "hasDownstairsWc": boolean,
              "hasMasterEnsuite": boolean,
              "totalBathrooms": integer,
              "livingRoomLocation": "Rear" | "Front" | "Through-Lounge",
              "directGardenAccessFromLiving": boolean,
              "gardenSightlineFromSofa": "Direct (Watch kids from sofa)" | "Partial via Kitchen/Diner" | "None",
              "kitchenLayout": string,
              "kitchenExtensionPotentialToRear": boolean,
              "hasUtilityRoom": boolean,
              "hasDedicatedStudyOrOffice": boolean,
              "garageType": "Integral" | "Detached" | "Attached" | "Converted" | "None",
              "gardenEnclosedForKids": boolean,
              "gardenOrientation": "South" | "South-West" | "West" | "East" | "North" | "Unknown",
              "drivewayCarCapacity": integer,
              "interiorCondition": "Walk-in / Modern" | "Good / Minor Cosmetic" | "Needs Renovation",
              "epcRating": string,
              "heatingType": string,
              "extractedHighlights": [string]
            }

            Property Evidence:
            """ + fullEvidenceText;
    }

    public static Map<String, Object> metadataJsonSchema() {
        Map<String, Object> bool = Map.of("type", "boolean");
        Map<String, Object> integer = Map.of("type", "integer");
        Map<String, Object> nullableInt = Map.of("type", List.of("integer", "null"));
        Map<String, Object> str = Map.of("type", "string");
        Map<String, Object> nullableStr = Map.of("type", List.of("string", "null"));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("hasDownstairsWc", bool);
        props.put("hasMasterEnsuite", bool);
        props.put("totalBathrooms", integer);
        props.put("livingRoomLocation", Map.of("type", "string", "enum", List.of("Rear", "Front", "Through-Lounge")));
        props.put("directGardenAccessFromLiving", bool);
        props.put("gardenSightlineFromSofa", Map.of("type", "string", "enum",
            List.of("Direct (Watch kids from sofa)", "Partial via Kitchen/Diner", "None")));
        props.put("kitchenLayout", str);
        props.put("kitchenExtensionPotentialToRear", bool);
        props.put("hasUtilityRoom", bool);
        props.put("hasDedicatedStudyOrOffice", bool);
        props.put("garageType", Map.of("type", "string", "enum", List.of("Integral", "Detached", "Attached", "Double", "Single", "Converted", "None")));
        props.put("gardenEnclosedForKids", bool);
        props.put("gardenOrientation", Map.of("type", "string", "enum",
            List.of("South", "South-West", "South-East", "West", "East", "North", "North-West", "North-East", "Unknown")));
        props.put("drivewayCarCapacity", nullableInt);
        props.put("interiorCondition", Map.of("type", "string", "enum",
            List.of("Walk-in / Modern", "Good / Minor Cosmetic", "Needs Renovation")));
        props.put("epcRating", nullableStr);
        props.put("heatingType", nullableStr);
        props.put("extractedHighlights", Map.of("type", "array", "items", str));
        return Map.of("type", "object", "properties", props, "required", new ArrayList<>(props.keySet()));
    }

    public static String stripThinkTags(String text) {
        if (text == null) return "";
        String stripped = text.replaceAll("(?s)<think>.*?</think>", "");
        stripped = stripped.replaceAll("(?s)<think>.*$", "");
        return stripped.trim();
    }

    public static boolean isSkipNote(String note) {
        if (note == null) return false;
        String trimmed = note.trim();
        return trimmed.equalsIgnoreCase("SKIP")
            || trimmed.matches("(?i)^skip(?:\\s*[:.]|\\s+[\\-–]\\s*|\\s+(?:this|image|photo)\\b).*");
    }

    public static String buildSynthesisEvidence(String description, List<String> visualNotes) {
        String safeDesc = description == null ? "" : description.trim();
        if (safeDesc.length() > 4500) {
            safeDesc = safeDesc.substring(0, 4500) + "...";
        }
        if (visualNotes == null || visualNotes.isEmpty()) {
            return safeDesc;
        }
        StringBuilder floorplans = new StringBuilder();
        StringBuilder photos = new StringBuilder();
        int includedCount = 0;
        for (String note : visualNotes) {
            if (note == null || note.isBlank()) continue;
            if (note.startsWith("Floorplan ")) {
                if (floorplans.length() + note.length() + 1 <= 4000) {
                    floorplans.append(note).append('\n');
                    includedCount++;
                }
            } else {
                int remainingForPhotos = 13500 - safeDesc.length() - floorplans.length() - 120;
                if (photos.length() + note.length() + 1 <= Math.min(5500, remainingForPhotos)) {
                    photos.append(note).append('\n');
                    includedCount++;
                }
            }
        }
        StringBuilder combined = new StringBuilder(safeDesc);
        combined.append("\n\n--- VISUAL INSPECTION NOTES FROM ").append(includedCount).append(" INSPECTED IMAGES ---\n");
        if (floorplans.length() > 0) combined.append(floorplans);
        if (photos.length() > 0) combined.append(photos);
        String result = combined.toString().trim();
        return result.length() > 14_000 ? result.substring(0, 14_000) : result;
    }

    public static String extractCleanJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = stripThinkTags(raw);
        int firstBrace = cleaned.indexOf('{');
        if (firstBrace < 0) return cleaned;

        int lastBrace = cleaned.lastIndexOf('}');
        if (lastBrace > firstBrace) {
            String candidate = cleaned.substring(firstBrace, lastBrace + 1);
            if (!hasUnclosedQuotes(candidate)) {
                return candidate;
            }
        }
        return repairTruncatedJson(cleaned.substring(firstBrace));
    }

    private static boolean hasUnclosedQuotes(String s) {
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (c == '\\') {
                escape = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
        }
        return inString;
    }

    public static String repairTruncatedJson(String json) {
        if (json == null || json.isBlank()) return json;
        StringBuilder sb = new StringBuilder(json.trim());

        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (c == '\\') {
                escape = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
        }
        if (inString && escape && sb.length() > 0) {
            sb.deleteCharAt(sb.length() - 1);
        }
        if (inString) {
            sb.append('"');
        }

        trimTrailingWhitespace(sb);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == ':') {
            sb.deleteCharAt(sb.length() - 1);
            trimTrailingWhitespace(sb);
            stripTrailingStringTokenIfKey(sb);
        } else {
            stripTrailingDanglingKeyOnly(sb);
        }

        trimTrailingWhitespace(sb);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == ',') {
            sb.deleteCharAt(sb.length() - 1);
            trimTrailingWhitespace(sb);
        } else if (sb.length() > 0 && (sb.charAt(sb.length() - 1) == '-' || sb.charAt(sb.length() - 1) == '.')) {
            sb.append('0');
        }

        int openBraces = 0;
        int openBrackets = 0;
        inString = false;
        escape = false;
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (c == '\\') {
                escape = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
            } else if (!inString) {
                if (c == '{') openBraces++;
                else if (c == '}') openBraces = Math.max(0, openBraces - 1);
                else if (c == '[') openBrackets++;
                else if (c == ']') openBrackets = Math.max(0, openBrackets - 1);
            }
        }
        while (openBrackets > 0) {
            sb.append(']');
            openBrackets--;
        }
        while (openBraces > 0) {
            sb.append('}');
            openBraces--;
        }
        return sb.toString();
    }

    private static void trimTrailingWhitespace(StringBuilder sb) {
        while (sb.length() > 0 && Character.isWhitespace(sb.charAt(sb.length() - 1))) {
            sb.deleteCharAt(sb.length() - 1);
        }
    }

    private static void stripTrailingStringTokenIfKey(StringBuilder sb) {
        if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '"') return;
        int openQuote = findMatchingOpenQuote(sb, sb.length() - 1);
        if (openQuote > 0) {
            sb.delete(openQuote, sb.length());
            trimTrailingWhitespace(sb);
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) == ',') {
                sb.deleteCharAt(sb.length() - 1);
            }
        }
    }

    private static void stripTrailingDanglingKeyOnly(StringBuilder sb) {
        if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '"') return;
        int openQuote = findMatchingOpenQuote(sb, sb.length() - 1);
        if (openQuote <= 0) return;
        int p = openQuote - 1;
        while (p >= 0 && Character.isWhitespace(sb.charAt(p))) p--;
        if (p >= 0 && sb.charAt(p) == '{') {
            sb.delete(openQuote, sb.length());
        } else if (p >= 0 && sb.charAt(p) == ',') {
            if (enclosingContainerIsObject(sb, p)) {
                sb.delete(p, sb.length());
            }
        }
    }

    private static boolean enclosingContainerIsObject(StringBuilder sb, int beforeIdx) {
        boolean inStr = false;
        boolean esc = false;
        char lastOpened = '{';
        List<Character> stack = new ArrayList<>();
        for (int i = 0; i < beforeIdx; i++) {
            char c = sb.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == '"') { inStr = !inStr; continue; }
            if (!inStr) {
                if (c == '{') { stack.add('{'); }
                else if (c == '}') { if (!stack.isEmpty() && stack.get(stack.size() - 1) == '{') stack.remove(stack.size() - 1); }
                else if (c == '[') { stack.add('['); }
                else if (c == ']') { if (!stack.isEmpty() && stack.get(stack.size() - 1) == '[') stack.remove(stack.size() - 1); }
            }
        }
        if (!stack.isEmpty()) {
            lastOpened = stack.get(stack.size() - 1);
        }
        return lastOpened == '{';
    }

    private static int findMatchingOpenQuote(StringBuilder sb, int closeQuoteIdx) {
        boolean inStr = false;
        boolean esc = false;
        int lastStart = -1;
        for (int i = 0; i <= closeQuoteIdx; i++) {
            char c = sb.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == '"') {
                if (!inStr) {
                    inStr = true;
                    lastStart = i;
                } else {
                    if (i == closeQuoteIdx) return lastStart;
                    inStr = false;
                }
            }
        }
        return -1;
    }
}
