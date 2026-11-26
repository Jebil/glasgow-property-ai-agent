package com.glasgow.propertyagent.service.ai;

import com.glasgow.propertyagent.model.ExtractedPropertyMetadata;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REF-02: Deterministic regex-based property metadata parser used when local Ollama is offline
 * or if JSON synthesis encounters an error.
 */
@Component
public class HeuristicMetadataExtractor {

    private static final Pattern WC_PATTERN = Pattern.compile(
        "\\b(?:"
        + "cloakroom(?:\\s+w\\.?c\\.?)?"
        + "|downstairs\\s+(?:w\\.?c\\.?|toilet|cloakroom)"
        + "|ground[\\s-]+floor\\s+(?:w\\.?c\\.?|toilet|cloakroom)"
        + "|guest\\s+(?:w\\.?c\\.?|toilet|cloakroom)"
        + "|separate\\s+(?:w\\.?c\\.?|toilet)"
        + "|additional\\s+(?:w\\.?c\\.?|toilet)"
        + "|two[\\s-]+piece\\s+(?:w\\.?c\\.?|cloakroom)"
        + "|(?:w\\.?c\\.?|toilet)\\s+(?:off|accessed\\s+from)\\s+(?:the\\s+)?(?:hall|hallway|vestibule|utility|porch)"
        + ")\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern ENSUITE_PATTERN = Pattern.compile(
        "\\b(?:en-?suite|en\\s+suite|master\\s+en)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern UTILITY_PATTERN = Pattern.compile(
        "\\butility\\s+(?:room|space|area)\\b|\\bseparate\\s+utility\\b|\\butility\\b(?!\\s*bill)",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern STUDY_WORD_PATTERN = Pattern.compile(
        "\\b(?:study\\s+room|home\\s+office|dedicated\\s+office|study/bedroom|bedroom/study|study|office\\s+room)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NON_RESIDENTIAL_OFFICE_PATTERN = Pattern.compile(
        "\\b(?:post|sorting|estate|ticket|booking|council|solicitors?|branch|head|box|sales|letting)\\s+office\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern GARAGE_WORD_PATTERN = Pattern.compile(
        "\\bgarage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern GARAGE_CONVERSION_PATTERN = Pattern.compile(
        "\\b(?:converted\\s+garage|garage\\s+conversion)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern INTEGRAL_GARAGE_PATTERN = Pattern.compile(
        "\\b(?:integral|integrated)\\s+(?:double\\s+|single\\s+)?garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DETACHED_GARAGE_PATTERN = Pattern.compile(
        "\\bdetached\\s+(?:double\\s+|single\\s+)?garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern ATTACHED_GARAGE_PATTERN = Pattern.compile(
        "\\battached\\s+(?:double\\s+|single\\s+)?garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DOUBLE_GARAGE_PATTERN = Pattern.compile(
        "\\bdouble\\s+garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern TANDEM_GARAGE_PATTERN = Pattern.compile(
        "\\btandem\\s+garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SINGLE_GARAGE_PATTERN = Pattern.compile(
        "\\bsingle\\s+garage\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DRIVEWAY_4_PATTERN = Pattern.compile(
        "\\b(?:four[-\\s]+car|4[-\\s]*car|4\\+\\s*cars?|up\\s+to\\s+4\\s+cars|space\\s+for\\s+(?:4|four)\\s+cars)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DRIVEWAY_3_PATTERN = Pattern.compile(
        "\\b(?:triple\\s+(?:monoblock\\s+)?driveway|three[-\\s]+car|3[-\\s]*car|3\\+\\s*cars?|for\\s+(?:3|three)\\s+cars|space\\s+for\\s+(?:3|three)\\s+cars)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DRIVEWAY_2_PATTERN = Pattern.compile(
        "\\b(?:double\\s+(?:monoblock\\s+)?driveway|two[-\\s]+car|2[-\\s]*car|for\\s+(?:2|two)\\s+cars|space\\s+for\\s+(?:2|two)\\s+(?:cars|vehicles)|multiple\\s+(?:cars|vehicles)|several\\s+cars|multi[-\\s]?car|ample\\s+driveway)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DRIVEWAY_GENERAL_PATTERN = Pattern.compile(
        "\\b(?:driveway|monoblock\\s+drive|off[-\\s]+street\\s+parking|allocated\\s+parking|dedicated\\s+parking|private\\s+parking|residents?\\s+parking|allocated\\s+space|parking\\s+space)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SOUTH_GARDEN_PATTERN = Pattern.compile(
        "\\b(?:south[-\\s]+facing(?:\\s+(?:rear\\s+)?garden)?|sunny\\s+rear(?:\\s+garden)?)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern EV_CHARGER_PATTERN = Pattern.compile(
        "\\b(?:ev\\s+charg(?:er|ing)|electric\\s+vehicle\\s+charg(?:er|ing)|pod\\s*point|zappi)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern EPC_EXTRACT_GROUP = Pattern.compile(
        "(?i)\\bepc\\b(?:\\s*(?:rating|band|grade|score|certificate))?(?:\\s*(?:is|of|:|-|–)\\s*|\\s+(?:band|rating|grade)\\s+)((?-i:[A-G]))\\b"
    );

    private static final Pattern DIRECT_NEGATION_PATTERN = Pattern.compile(
        "\\b(?:no|not|without|lacks?|lacking|neither|nor|absent|none|non[-\\s]+)\\s*(?:a|an|any|the)?\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern OR_LIST_NEGATION_PATTERN = Pattern.compile(
        "\\b(?:no|neither|without|lacks?|lacking)\\s+[^.;,\\n\\r]{1,28}\\b(?:or|nor)\\s+(?:a|an|any|the)?\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    public ExtractedPropertyMetadata extract(String description) {
        String rawText = description == null ? "" : description;
        String lower = rawText.toLowerCase(Locale.ROOT);

        boolean wc = hasPositiveSignal(rawText, WC_PATTERN);
        boolean ensuite = hasPositiveSignal(rawText, ENSUITE_PATTERN);

        boolean loungeRear = lower.contains("rear lounge") || lower.contains("rear-facing lounge")
                || lower.contains("lounge to the rear") || lower.contains("lounge with french doors")
                || lower.contains("lounge with patio doors") || lower.contains("lounge with bi-fold")
                || lower.contains("living room with french doors") || lower.contains("family room to the rear");
        boolean hasPatioOrFrench = lower.contains("french doors") || lower.contains("patio doors")
                || lower.contains("bi-fold") || lower.contains("bifold") || lower.contains("sliding doors")
                || lower.contains("doors opening directly onto") || lower.contains("direct access to the rear garden");

        boolean directLivingGarden = loungeRear || ((lower.contains("lounge") && !lower.contains("lounge to front") && !lower.contains("front-facing lounge")) && hasPatioOrFrench && !lower.contains("kitchen/dining area features") && !lower.contains("dining kitchen with french"));
        boolean partialKitchenGarden = !directLivingGarden && hasPatioOrFrench;

        boolean utility = hasPositiveSignal(rawText, UTILITY_PATTERN);

        String studySanitized = NON_RESIDENTIAL_OFFICE_PATTERN.matcher(rawText).replaceAll(" ");
        boolean study = hasPositiveSignal(studySanitized, STUDY_WORD_PATTERN);

        boolean enclosed = lower.contains("enclosed") || lower.contains("fenced") || lower.contains("child-safe")
                || lower.contains("private rear garden") || lower.contains("secure rear garden");
        boolean extensionPotential = lower.contains("extension") || lower.contains("generous plot")
                || lower.contains("corner plot") || lower.contains("substantial plot") || lower.contains("additional lawn space to the side");

        String orientation = extractGardenOrientation(rawText);

        List<String> highlights = new ArrayList<>();
        if (lower.contains("cul-de-sac") || lower.contains("cul de sac")) highlights.add("Quiet cul-de-sac setting");
        if (orientation.startsWith("South") || hasPositiveSignal(rawText, SOUTH_GARDEN_PATTERN)) {
            highlights.add("South-facing / sunny rear garden");
        }
        if (lower.contains("walk-in") || lower.contains("immaculate") || lower.contains("show home condition")) highlights.add("Walk-in modern condition");
        if (hasPatioOrFrench) highlights.add("Patio / French doors to rear garden");
        if (utility) highlights.add("Dedicated utility room");
        if (study) highlights.add("Dedicated home office / study");
        if (lower.contains("solar")) highlights.add("Solar panels installed");
        if (hasPositiveSignal(rawText, DRIVEWAY_GENERAL_PATTERN)) highlights.add("Private driveway");
        if (hasPositiveSignal(rawText, EV_CHARGER_PATTERN)) highlights.add("EV charger installed");
        if (lower.contains("fitted wardrobe") || lower.contains("built-in wardrobe") || lower.contains("integrated wardrobe") || lower.contains("sliding wardrobe") || lower.contains("fitted robe")) highlights.add("Fitted / built-in wardrobes");
        if (lower.contains("under-stairs") || lower.contains("under stairs") || lower.contains("storage cupboard") || lower.contains("walk-in cupboard")) highlights.add("Under-stairs / integrated storage cupboard");
        if (lower.contains("pantry") || lower.contains("larder")) highlights.add("Pantry / larder storage");
        if (lower.contains("eaves storage") || lower.contains("floored attic") || lower.contains("floored loft") || lower.contains("loft storage")) highlights.add("Floored attic / eaves storage");

        String sightline = directLivingGarden
            ? "Direct (Watch kids from sofa)"
            : (partialKitchenGarden ? "Partial via Kitchen/Diner patio doors" : "Standard window view");

        String garageType = extractGarageType(rawText);
        Integer drivewayCapacity = extractDrivewayCapacity(rawText);

        // Parse EPC safely against original-cased text (while accepting explicit "Band b" / ": c" with separator)
        Matcher epcMatcher = EPC_EXTRACT_GROUP.matcher(rawText);
        String epcRating = null;
        if (epcMatcher.find() && !isNegatedMatch(rawText, epcMatcher.start())) {
            epcRating = epcMatcher.group(1).toUpperCase(Locale.ROOT);
        } else {
            // Also accept explicit lowercase band after explicit "epc rating:" / "epc band "
            Matcher lowerExplicit = Pattern.compile(
                "\\bepc\\s+(?:rating|band|grade)\\s*(?:is|of|:|-|–)\\s*([a-g])\\b",
                Pattern.CASE_INSENSITIVE
            ).matcher(rawText);
            if (lowerExplicit.find() && !isNegatedMatch(rawText, lowerExplicit.start())) {
                epcRating = lowerExplicit.group(1).toUpperCase(Locale.ROOT);
            }
        }

        String heatingType = null;
        if (lower.contains("gas central heating") || lower.contains("gas heating") || lower.contains("gch")) {
            heatingType = "Gas Central Heating";
        } else if (lower.contains("heat pump") || lower.contains("air source")) {
            heatingType = "Air Source Heat Pump";
        } else if (lower.contains("electric heating") || lower.contains("electric storage")) {
            heatingType = "Electric";
        } else if (lower.contains("district heating")) {
            heatingType = "District Heating";
        }

        String condition = (lower.contains("walk-in") || lower.contains("immaculate") || lower.contains("show home"))
            ? "Walk-in / Modern"
            : (lower.contains("renovation") || lower.contains("modernisation") || lower.contains("modernization") || lower.contains("in need of upgrade")
                ? "Needs Renovation" : "Good / Minor Cosmetic");

        return new ExtractedPropertyMetadata(
            wc,
            ensuite,
            (wc && ensuite) ? 3 : (ensuite || wc ? 2 : 1),
            directLivingGarden ? "Rear" : "Front",
            directLivingGarden,
            sightline,
            lower.contains("kitchen/dining") || lower.contains("kitchen/diner") || lower.contains("dining kitchen")
                ? "Open-plan Kitchen/Diner" : "Fitted Kitchen",
            extensionPotential,
            utility,
            study,
            garageType,
            enclosed,
            orientation,
            drivewayCapacity,
            condition,
            epcRating,
            heatingType,
            highlights
        );
    }

    private static String extractGarageType(String text) {
        if (hasPositiveSignal(text, INTEGRAL_GARAGE_PATTERN)) {
            return "Integral";
        }
        if (hasPositiveSignal(text, DETACHED_GARAGE_PATTERN)) {
            return "Detached";
        }
        if (hasPositiveSignal(text, ATTACHED_GARAGE_PATTERN)) {
            return "Attached";
        }
        if (hasPositiveSignal(text, DOUBLE_GARAGE_PATTERN)) {
            return "Double";
        }
        if (hasPositiveSignal(text, TANDEM_GARAGE_PATTERN)) {
            return "Tandem";
        }
        if (hasPositiveSignal(text, SINGLE_GARAGE_PATTERN)) {
            return "Single";
        }
        if (hasPositiveSignal(text, GARAGE_CONVERSION_PATTERN)) {
            return "Converted";
        }
        // Strip conversion mentions before checking bare "garage" so "garage conversion" isn't re-matched as an active garage
        String withoutConversions = GARAGE_CONVERSION_PATTERN.matcher(text).replaceAll(" ");
        if (hasPositiveSignal(withoutConversions, GARAGE_WORD_PATTERN)) {
            return "Single";
        }
        return "None";
    }

    private static Integer extractDrivewayCapacity(String text) {
        if (hasPositiveSignal(text, DRIVEWAY_4_PATTERN)) {
            return 4;
        }
        if (hasPositiveSignal(text, DRIVEWAY_3_PATTERN)) {
            return 3;
        }
        if (hasPositiveSignal(text, DRIVEWAY_2_PATTERN)) {
            return 2;
        }
        if (hasPositiveSignal(text, DRIVEWAY_GENERAL_PATTERN)) {
            return 1;
        }
        return null;
    }

    private static String extractGardenOrientation(String text) {
        if (hasPositiveSignal(text, Pattern.compile("\\bsouth[-\\s]+west(?:\\s+facing)?\\b", Pattern.CASE_INSENSITIVE))) {
            return "South-West";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\bsouth[-\\s]+east(?:\\s+facing)?\\b", Pattern.CASE_INSENSITIVE))) {
            return "South-East";
        }
        if (hasPositiveSignal(text, SOUTH_GARDEN_PATTERN)) {
            return "South";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\bnorth[-\\s]+west[-\\s]+facing\\b", Pattern.CASE_INSENSITIVE))) {
            return "North-West";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\bnorth[-\\s]+east[-\\s]+facing\\b", Pattern.CASE_INSENSITIVE))) {
            return "North-East";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\bwest[-\\s]+facing(?:\\s+(?:rear\\s+)?garden)?\\b", Pattern.CASE_INSENSITIVE))) {
            return "West";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\beast[-\\s]+facing(?:\\s+(?:rear\\s+)?garden)?\\b", Pattern.CASE_INSENSITIVE))) {
            return "East";
        }
        if (hasPositiveSignal(text, Pattern.compile("\\bnorth[-\\s]+facing(?:\\s+(?:rear\\s+)?garden)?\\b", Pattern.CASE_INSENSITIVE))) {
            return "North";
        }
        return "Unknown";
    }

    private static boolean hasPositiveSignal(String text, Pattern pattern) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            if (!isNegatedMatch(text, m.start())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNegatedMatch(String text, int matchStart) {
        int lookbackStart = Math.max(0, matchStart - 48);
        String prefix = text.substring(lookbackStart, matchStart);
        // Cut at last clause separator so negations in prior clauses/sentences don't bleed through
        int lastStop = Math.max(
            Math.max(prefix.lastIndexOf('.'), prefix.lastIndexOf(';')),
            Math.max(prefix.lastIndexOf(','), Math.max(prefix.lastIndexOf('\n'), prefix.lastIndexOf('\r')))
        );
        if (lastStop >= 0) {
            prefix = prefix.substring(lastStop + 1);
        }
        return DIRECT_NEGATION_PATTERN.matcher(prefix).find()
            || OR_LIST_NEGATION_PATTERN.matcher(prefix).find()
            || prefix.trim().toLowerCase(Locale.ROOT).matches("^(?:.*\\s+)?(?:no|not|without|lacks|lacking|none|neither)$");
    }
}
