package com.glasgow.propertyagent.service.ai;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure static prompt templates, JSON schemas, evidence formatters, and truncated-JSON repair helpers
 * extracted from {@link OllamaAgentService}.
 */
public final class OllamaPromptTemplates {

    private static final Pattern PHOTO_EXTERIOR_PRIORITY_PATTERN = Pattern.compile(
        "\\b(?:garden|patio|french\\s+door|bi-?fold|sliding\\s+door|driveway|monoblock|garage|parking|exterior|rear\\s+elevation|lawn|fence|conservatory|extension|plot)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PHOTO_LAYOUT_PRIORITY_PATTERN = Pattern.compile(
        "\\b(?:kitchen|lounge|living|en-?suite|ensuite|w\\.?c\\.?|cloakroom|toilet|bathroom|shower|utility|office|study)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private OllamaPromptTemplates() {}

    public static String commutePrompt(String targetLabel, String groundedDossier) {
        return """
            You are a Greater Glasgow public transport & family commuter analyst.
            Analyze the commute from this property to "%s" using ONLY the verified ScotRail, SPT Subway, OpenStreetMap/NaPTAN bus, and listing facts below.
            STRICT RULE: Never invent train times, station distances, or bus route numbers — quote ONLY the exact numbers from the Verified Transit Dossier.
            Write a concise 4-bullet breakdown (plain text with bullet headings, max 180 words total):
            • Primary Fastest Commute: Best option, exact station/stop distance (walk vs drive), in-vehicle mins, total door-to-target mins, and peak frequency.
            • Alternative Station / Park & Ride Comparison: Compare the #1 closest station against #2/#3 nearby ScotRail or Subway Park & Ride hubs (especially if a slightly further station has faster door-to-target time, free parking spaces, or Category A lifts).
            • Bus & Disruption Backup: Nearest NaPTAN/OSM bus stop, walk time, route numbers/operator, and Subway backup.
            • Family, Pram & Estate-Agent Notes: Step-free ORR category (A vs B1/B2), parking practicality, and any local transport clues from the listing text.

            VERIFIED TRANSIT DOSSIER:
            %s
            """.formatted(targetLabel, groundedDossier);
    }

    public static String floorplanPrompt() {
        return "Inspect this UK residential floorplan and output ONLY features VISIBLY PRINTED on the plan (max 180 words, bullets only). " +
            "STRICT RULE: Report ONLY rooms, dimensions, and labels actually drawn on the plan — OMIT absent features completely (do NOT write 'no en-suite', 'no WC', or 'extension feasibility cannot be determined'). Quote printed dimensions directly without conversion math.\n" +
            "- Rooms & Dimensions (All Floors): Printed room names, floor labels, and dimensions.\n" +
            "- Storage & Fixtures Shown: Only if visibly marked — e.g. ground-floor WC, en-suite attached to a bedroom, utility room, garage, fitted wardrobes ('W'), cupboards ('Store'/'Cup').\n" +
            "- Garden / Rear Flow: Only if French/patio/bi-fold doors or rear plot boundaries are visibly drawn.";
    }

    public static String photoBatchPrompt(int count) {
        StringBuilder promptBuilder = new StringBuilder();
        promptBuilder.append("You are an expert UK chartered residential surveyor inspecting ").append(count).append(" sequential listing photos.\n")
            .append("Disregard loose seller staging (artwork, rugs). For each photo [1] to [").append(count).append("], write ONE crisp factual sentence covering ONLY what is visibly clear:\n")
            .append("- Room identity & furniture fit/condition (e.g. modern vs dated fixtures, King/Double bed or 3-piece suite fit, wide-angle distortion).\n")
            .append("- Key buyer features ONLY if clearly visible: lounge French/patio/bi-fold garden doors, private driveway/car capacity or garage, enclosed flat rear lawn, utility room, or fitted wardrobes/cupboards. Never guess an en-suite from a photo alone.\n")
            .append("Reply 'SKIP' if a photo is purely an EPC chart, map, or agency logo.\n")
            .append("Format strictly as:\n");
        for (int i = 1; i <= count; i++) {
            promptBuilder.append("[").append(i).append("] <1 concise factual sentence>\n");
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
            - STRICT GROUNDING RULE: Default EVERY boolean flag to false and drivewayCarCapacity to 0 unless explicitly and positively confirmed in the Property Evidence below. NEVER guess or assume a feature from typical UK house layouts or from a generic bathroom/bedroom photo.
            - hasMasterEnsuite: Set true ONLY if listing text or floorplan explicitly confirms an en-suite or Jack-and-Jill bathroom attached to a bedroom. NEVER set true from a family bathroom, main shower room, downstairs WC, or negated text ("no en-suite").
            - hasDownstairsWc: Set true ONLY if a ground-floor WC, cloakroom, or downstairs toilet separate from the main bathroom is explicitly stated or shown on the floorplan.
            - directGardenAccessFromLiving: Set true ONLY if the lounge / living room itself has direct French, patio, sliding, or bi-fold doors to the rear garden. Do NOT set true if garden access is only via the hallway, utility, or kitchen/diner alone.
            - kitchenExtensionPotentialToRear: Set false if the kitchen is located at the front; set true ONLY when the kitchen is at the rear and extension potential or generous rear plot space is supported.
            - drivewayCarCapacity: Set 0 unless a private driveway, garage, or dedicated off-street parking bay is explicitly stated or visible in exterior photos.
            - epcRating: MUST be a single uppercase band letter ("A" through "G") ONLY if explicitly stated in the evidence, otherwise "Unknown". NEVER put NHBC warranty, builder ratings, or electrical notes here.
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
              "garageType": "Integral" | "Detached" | "Attached" | "Double" | "Single" | "Tandem" | "Converted" | "None",
              "gardenEnclosedForKids": boolean,
              "gardenOrientation": "South" | "South-West" | "South-East" | "West" | "East" | "North" | "North-West" | "North-East" | "Unknown",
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
        props.put("garageType", Map.of("type", "string", "enum", List.of("Integral", "Detached", "Attached", "Double", "Single", "Tandem", "Converted", "None")));
        props.put("gardenEnclosedForKids", bool);
        props.put("gardenOrientation", Map.of("type", "string", "enum",
            List.of("South", "South-West", "South-East", "West", "East", "North", "North-West", "North-East", "Unknown")));
        props.put("drivewayCarCapacity", nullableInt);
        props.put("interiorCondition", Map.of("type", "string", "enum",
            List.of("Walk-in / Modern", "Good / Minor Cosmetic", "Needs Renovation")));
        props.put("epcRating", Map.of("type", "string", "enum",
            List.of("A", "B", "C", "D", "E", "F", "G", "Unknown")));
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
        List<String> allPhotos = new ArrayList<>();
        Set<String> seenNormalized = new HashSet<>();
        int includedCount = 0;
        for (String note : visualNotes) {
            if (note == null || note.isBlank()) continue;
            String trimmed = note.trim();
            if (!seenNormalized.add(trimmed.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (trimmed.startsWith("Floorplan ")) {
                if (floorplans.length() + trimmed.length() + 1 <= 4000) {
                    floorplans.append(trimmed).append('\n');
                    includedCount++;
                }
            } else {
                allPhotos.add(trimmed);
            }
        }

        int photoBudget = Math.max(0, Math.min(6000, 13500 - safeDesc.length() - floorplans.length() - 120));
        List<Integer> tier0 = new ArrayList<>();
        List<Integer> tier1 = new ArrayList<>();
        List<Integer> tier2 = new ArrayList<>();
        for (int i = 0; i < allPhotos.size(); i++) {
            String p = allPhotos.get(i);
            if (PHOTO_EXTERIOR_PRIORITY_PATTERN.matcher(p).find()) {
                tier0.add(i);
            } else if (PHOTO_LAYOUT_PRIORITY_PATTERN.matcher(p).find()) {
                tier1.add(i);
            } else {
                tier2.add(i);
            }
        }

        List<Integer> chosenIndices = new ArrayList<>();
        int usedPhotoChars = 0;
        for (List<Integer> tier : List.of(tier0, tier1, tier2)) {
            for (int idx : tier) {
                int cost = allPhotos.get(idx).length() + 1;
                if (usedPhotoChars + cost <= photoBudget) {
                    chosenIndices.add(idx);
                    usedPhotoChars += cost;
                }
            }
        }
        Collections.sort(chosenIndices);

        StringBuilder photos = new StringBuilder();
        for (int idx : chosenIndices) {
            photos.append(allPhotos.get(idx)).append('\n');
            includedCount++;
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

        int searchFrom = firstBrace;
        while (searchFrom >= 0 && searchFrom < cleaned.length()) {
            int endIdx = findMatchingBraceEnd(cleaned, searchFrom);
            if (endIdx > searchFrom) {
                return cleaned.substring(searchFrom, endIdx + 1);
            }
            searchFrom = cleaned.indexOf('{', searchFrom + 1);
        }
        return repairTruncatedJson(cleaned.substring(firstBrace));
    }

    private static int findMatchingBraceEnd(String s, int openIdx) {
        boolean inString = false;
        boolean escape = false;
        Deque<Character> stack = new ArrayDeque<>();
        for (int i = openIdx; i < s.length(); i++) {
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
            } else if (!inString) {
                if (c == '{') stack.push('}');
                else if (c == '[') stack.push(']');
                else if (c == '}' || c == ']') {
                    if (stack.isEmpty() || stack.pop() != c) {
                        return -1;
                    }
                    if (stack.isEmpty()) {
                        return i;
                    }
                }
            }
        }
        return -1;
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
            // Strip incomplete unicode escape sequence before closing quote
            int len = sb.length();
            for (int back = 1; back <= Math.min(5, len); back++) {
                if (sb.charAt(len - back) == '\\' && back < len && len - back + 1 < len && sb.charAt(len - back + 1) == 'u') {
                    boolean allHex = true;
                    for (int k = len - back + 2; k < len; k++) {
                        char hc = sb.charAt(k);
                        if (!((hc >= '0' && hc <= '9') || (hc >= 'a' && hc <= 'f') || (hc >= 'A' && hc <= 'F'))) {
                            allHex = false;
                            break;
                        }
                    }
                    if (allHex && (len - (len - back + 2)) < 4) {
                        sb.setLength(len - back);
                    }
                    break;
                }
            }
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
        completeTruncatedJsonLiteral(sb);
        trimTrailingWhitespace(sb);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == ',') {
            sb.deleteCharAt(sb.length() - 1);
            trimTrailingWhitespace(sb);
        } else if (sb.length() > 0 && (sb.charAt(sb.length() - 1) == '-' || sb.charAt(sb.length() - 1) == '.')) {
            sb.append('0');
        }

        Deque<Character> closingStack = new ArrayDeque<>();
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
                if (c == '{') closingStack.push('}');
                else if (c == '[') closingStack.push(']');
                else if ((c == '}' || c == ']') && !closingStack.isEmpty() && closingStack.peek() == c) {
                    closingStack.pop();
                }
            }
        }
        while (!closingStack.isEmpty()) {
            sb.append(closingStack.pop());
        }
        return sb.toString();
    }

    private static void completeTruncatedJsonLiteral(StringBuilder sb) {
        if (sb.length() == 0) return;
        int end = sb.length();
        int start = end;
        while (start > 0 && Character.isLetter(sb.charAt(start - 1))) {
            start--;
        }
        if (start == end) return;
        String token = sb.substring(start, end);
        int prev = start - 1;
        while (prev >= 0 && Character.isWhitespace(sb.charAt(prev))) {
            prev--;
        }
        if (prev >= 0) {
            char delim = sb.charAt(prev);
            if (delim != ':' && delim != ',' && delim != '[') {
                return;
            }
        }
        if ("t".equals(token) || "tr".equals(token) || "tru".equals(token)) {
            sb.replace(start, end, "true");
        } else if ("f".equals(token) || "fa".equals(token) || "fal".equals(token) || "fals".equals(token)) {
            sb.replace(start, end, "false");
        } else if ("n".equals(token) || "nu".equals(token) || "nul".equals(token)) {
            sb.replace(start, end, "null");
        }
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
