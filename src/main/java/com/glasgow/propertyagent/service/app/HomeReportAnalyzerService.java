package com.glasgow.propertyagent.service.app;

import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.glasgow.propertyagent.service.ai.OllamaPromptTemplates;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * FEAT-06: Scottish Home Report Inspector (Single Survey, Energy Report & Property Questionnaire).
 *
 * Extracts:
 * - Home Report Market Valuation (£) — distinguishing Section 4 Market Value from Section 3 Reinstatement Insurance
 * - Gross Internal Floor Area (m²)
 * - Council Tax Band (A–H) & EPC Energy Band (A–G)
 * - Single Survey Repair Category counts (Cat 1 / Cat 2 / Cat 3) & explicit Category 2/3 defect warnings
 *
 * Uses Apache PDFBox 3.x as primary PDF extractor (Type0/CIDFonts, /ToUnicode CMaps, /ObjStm, encrypted detection)
 * with a strictly memory-capped FlateDecode fallback for synthetic single-stream PDFs, plus optional local Ollama enrichment.
 */
@Service
public class HomeReportAnalyzerService {

    private static final Logger log = LoggerFactory.getLogger(HomeReportAnalyzerService.class);

    private static final int MAX_PDF_INPUT_BYTES = 25 * 1024 * 1024;
    private static final int MAX_PDF_PAGES = 150;
    private static final int MAX_EXTRACTED_CHARS = 1_500_000;
    private static final int MAX_FALLBACK_INFLATED_BYTES = 10 * 1024 * 1024;
    private static final int MAX_WARNINGS_DISPLAY = 12;
    private static final int MIN_TEXT_CHARS_BEFORE_OCR = 120;
    private static final int MAX_OCR_PAGES = 6;
    private static final float OCR_RENDER_DPI = 150f;
    private static final int OCR_MAX_DIMENSION = 1280;

    public record HomeReportAnalysis(
        Integer homeReportValuationGbp,
        Double floorAreaSqm,
        String councilTaxBand,
        String energyBand,
        int category1Count,
        int category2Count,
        int category3Count,
        List<String> repairWarnings,
        String summary,
        boolean llmEnriched
    ) {}

    private static final Pattern MARKET_VALUE_PATTERN = Pattern.compile(
        "(?:present\\s+market\\s+value|market\\s+value|current\\s+value|opinion\\s+of\\s+value|home\\s+report\\s+valuation)[^£]{0,220}£\\s*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{5,8})",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern GENERIC_VALUATION_PATTERN = Pattern.compile(
        "valuation[^£]{0,140}£\\s*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{5,8})",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern FLOOR_AREA_PATTERN = Pattern.compile(
        "(?:gross\\s+internal\\s+floor\\s+area|internal\\s+floor\\s+area|approximate\\s+floor\\s+area|floor\\s+area|extends\\s+to\\s+approximately)[^0-9]{0,80}([0-9]{2,4}(?:\\.[0-9]+)?)\\s*(?:m2|m²|sq\\.?\\s*m|square\\s+metres?)",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern GENERIC_SQM_PATTERN = Pattern.compile(
        "\\b([0-9]{2,4}(?:\\.[0-9]+)?)\\s*(?:m2|m²|sq\\.?\\s*m|square\\s+metres?)\\b",
        Pattern.CASE_INSENSITIVE
    );

    // Require case-sensitive uppercase [A-H] (or explicit Band/: before lowercase) so "Council Tax is a matter" never captures "A"
    private static final Pattern COUNCIL_TAX_PATTERN = Pattern.compile(
        "(?i)council\\s+tax(?:\\s+(?:band|rating|category))?[\\s:\\-–—]*(?:(?:is|band|rating)\\s+)?((?-i:[A-H]))\\b"
    );

    private static final Pattern COUNCIL_TAX_EXPLICIT_LOWER_PATTERN = Pattern.compile(
        "(?i)council\\s+tax\\s+(?:band|rating)\\s*(?:[:\\-–—]|is)\\s*([A-Ha-h])\\b"
    );

    // Require uppercase [A-G] (or explicit Band/: separator) and filter chart-scale rows cleanly
    private static final Pattern EPC_BAND_PATTERN = Pattern.compile(
        "(?i)(?:current\\s+energy\\s+efficiency\\s+rating|current\\s+energy\\s+rating|energy\\s+efficiency\\s+rating|energy\\s+performance\\s+rating|epc\\s+rating|epc\\s+band)[\\s:\\-–—]*(?:is\\s+|band\\s+|\\d{1,3}\\s*\\(?\\s*(?:band\\s*)?)?((?-i:[A-G]))\\b"
    );

    private static final Pattern EXPLICIT_REPAIR_CATEGORY_PATTERN = Pattern.compile(
        "(?:repair\\s+category|category)\\s*[:\\-–]?\\s*([123])\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LEGEND_BOILERPLATE_PATTERN = Pattern.compile(
        "(?:urgent\\s+repairs\\s+or\\s+replacement\\s+are\\s+needed\\s+now"
        + "|failure\\s+to\\s+deal\\s+with\\s+them"
        + "|repairs\\s+or\\s+replacement\\s+requiring\\s+future\\s+attention"
        + "|estimates\\s+are\\s+still\\s+advised"
        + "|no\\s+immediate\\s+action\\s+or\\s+repair\\s+is\\s+needed"
        + "|no\\s+immediate\\s+action\\s+(?:is\\s+)?needed"
        + "|meaning\\s+of\\s+repair\\s+categor"
        + "|repair\\s+category\\s+descriptions"
        + "|repair\\s+category\\s+definitions"
        + "|category\\s+[123]\\s*[-–:]\\s*(?:no\\s+immediate|repairs\\s+or\\s+replacement|urgent\\s+repairs))",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern EPC_SCALE_BOILERPLATE_PATTERN = Pattern.compile(
        "(?:92\\+|81[-–]91|69[-–]80|55[-–]68|39[-–]54|21[-–]38|1[-–]20|bands?\\s+a\\s+to\\s+g|a\\s+b\\s+c\\s+d\\s+e\\s+f\\s+g)",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern HIGH_PRIORITY_SECTION_ANCHOR_PATTERN = Pattern.compile(
        "(?:section\\s+4|market\\s+value|opinion\\s+of\\s+value|valuation\\s+and\\s+market\\s+comments|council\\s+tax|energy\\s+efficiency|gross\\s+internal|floor\\s+area|repair\\s+category\\s*[:\\-]?\\s*[23]|category\\s*[:\\-]?\\s*[23])",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern TARGETED_SECTION_ANCHOR_PATTERN = Pattern.compile(
        "(?:dampness|roof\\s+coverings|timber|japanese\\s+knotweed|structural\\s+movement|factors?\\s+charge|common\\s+repairs)",
        Pattern.CASE_INSENSITIVE
    );

    private static final List<String> SINGLE_SURVEY_SECTIONS = List.of(
        "Chimney stacks",
        "Roofing including roof space",
        "Roof coverings",
        "Sloping roofs",
        "Flat roofs",
        "Roof spaces",
        "Rainwater fittings",
        "Main walls",
        "Windows, external doors and joinery",
        "External decorations",
        "Conservatories / porches",
        "Communal areas",
        "Garages and permanent outbuildings",
        "Outside areas and boundaries",
        "Ceilings",
        "Internal walls",
        "Floors including sub floors",
        "Internal joinery and kitchen fittings",
        "Chimney breasts and fireplaces",
        "Internal decorations",
        "Cellars",
        "Electricity",
        "Gas",
        "Water, plumbing and bathroom fittings",
        "Heating and hot water",
        "Drainage",
        "Dampness, rot and infestation",
        "Structural movement"
    );

    private record SectionRowPattern(String section, Pattern pattern) {}

    private static final List<SectionRowPattern> SINGLE_SURVEY_ROW_PATTERNS = SINGLE_SURVEY_SECTIONS.stream()
        .map(sec -> new SectionRowPattern(
            sec,
            Pattern.compile(
                Pattern.quote(sec) + "[ \\t]+(?:repair[ \\t]+category[ \\t]*[:\\-]?[ \\t]*)?([123])\\b(?!\\.\\d|[ \\t]*(?:m\\b|mm\\b|cm\\b|ft\\b|bed|car|storey|year|phase|%|x\\b))([^\\n]{0,180})",
                Pattern.CASE_INSENSITIVE
            )
        ))
        .toList();

    private final ObjectMapper objectMapper;
    private final OllamaApiClient ollamaClient;
    private final String rankingModel;
    private final String visionModel;

    public HomeReportAnalyzerService() {
        this(new ObjectMapper(), null, "gemma4:e2b", "gemma4:e2b");
    }

    public HomeReportAnalyzerService(
            ObjectMapper objectMapper,
            OllamaApiClient ollamaClient,
            String rankingModel) {
        this(objectMapper, ollamaClient, rankingModel, rankingModel);
    }

    @Autowired
    public HomeReportAnalyzerService(
            ObjectMapper objectMapper,
            OllamaApiClient ollamaClient,
            @Value("${AI_RANKING_MODEL:${property-agent.ollama.ranking-model:gemma4:e2b}}") String rankingModel,
            @Value("${AI_VISION_MODEL:${property-agent.ollama.vision-model:gemma4:e2b}}") String visionModel) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.ollamaClient = ollamaClient;
        this.rankingModel = (rankingModel == null || rankingModel.isBlank()) ? "gemma4:e2b" : rankingModel;
        this.visionModel = (visionModel == null || visionModel.isBlank()) ? this.rankingModel : visionModel;
    }

    public HomeReportAnalysis analyzePdfBytes(byte[] pdfBytes, Integer askingPriceHint) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new IllegalArgumentException("Empty Home Report file uploaded.");
        }
        String extractedText;
        boolean usedVisionOcr = false;
        if (!isPdfBytes(pdfBytes)) {
            extractedText = extractTextFromPdfBytes(pdfBytes);
        } else {
            if (pdfBytes.length > MAX_PDF_INPUT_BYTES) {
                throw new IllegalArgumentException("Uploaded Home Report exceeds the 25 MB size limit.");
            }
            extractedText = "";
            try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setSortByPosition(true);
                int totalPages = doc.getNumberOfPages();
                if (totalPages > 0) {
                    stripper.setStartPage(1);
                    stripper.setEndPage(Math.min(totalPages, MAX_PDF_PAGES));
                }
                String pdfBoxText = stripper.getText(doc);
                if (pdfBoxText != null && !pdfBoxText.isBlank()) {
                    extractedText = normalizeExtractedText(pdfBoxText);
                }
                if (extractedText.trim().length() < MIN_TEXT_CHARS_BEFORE_OCR && ollamaClient != null) {
                    List<byte[]> pageImages = renderPdfPagesForOcr(doc, MAX_OCR_PAGES, OCR_RENDER_DPI);
                    String ocrText = extractTextFromRenderedPages(pageImages);
                    if (!ocrText.isBlank()) {
                        extractedText = extractedText.isBlank() ? ocrText : (extractedText + "\n\n" + ocrText);
                        usedVisionOcr = true;
                    }
                }
            } catch (InvalidPasswordException encrypted) {
                throw new IllegalArgumentException("This Home Report PDF is password-protected or encrypted and cannot be analyzed automatically.");
            } catch (Exception e) {
                log.debug("PDFBox structural parse failed (trying legacy stream fallback): {}", e.getMessage());
                extractedText = extractTextFromLegacyFlateStreams(pdfBytes);
            }
        }
        if (extractedText.isBlank()) {
            throw new IllegalArgumentException("Could not extract readable text from PDF (file may be a scanned image-only PDF; paste Single Survey text instead).");
        }
        HomeReportAnalysis analysis = analyzeHomeReportText(extractedText, askingPriceHint);
        if (usedVisionOcr) {
            String summary = analysis.summary();
            if (!summary.toLowerCase(Locale.ROOT).contains("vision ocr")) {
                summary = summary + " [Extracted via Vision OCR fallback]";
            }
            return new HomeReportAnalysis(
                analysis.homeReportValuationGbp(),
                analysis.floorAreaSqm(),
                analysis.councilTaxBand(),
                analysis.energyBand(),
                analysis.category1Count(),
                analysis.category2Count(),
                analysis.category3Count(),
                analysis.repairWarnings(),
                summary,
                true
            );
        }
        return analysis;
    }

    private static boolean isPdfBytes(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) return false;
        String head = new String(pdfBytes, 0, Math.min(pdfBytes.length, 32), StandardCharsets.ISO_8859_1);
        return head.contains("%PDF-");
    }

    /**
     * P3-04: Renders up to {@code maxPages} of a PDF into RGB JPEGs bounded to {@value #OCR_MAX_DIMENSION}px
     * for local multimodal Vision OCR when embedded text extraction is empty or scanned.
     */
    public List<byte[]> renderPdfPagesForOcr(byte[] pdfBytes, int maxPages, float dpi) {
        if (pdfBytes == null || pdfBytes.length == 0 || !isPdfBytes(pdfBytes)) {
            return List.of();
        }
        if (pdfBytes.length > MAX_PDF_INPUT_BYTES) {
            throw new IllegalArgumentException("Uploaded Home Report exceeds the 25 MB size limit.");
        }
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            return renderPdfPagesForOcr(doc, maxPages, dpi);
        } catch (InvalidPasswordException encrypted) {
            throw new IllegalArgumentException("This Home Report PDF is password-protected or encrypted and cannot be analyzed automatically.");
        } catch (Exception e) {
            log.debug("PDF page rasterization for Vision OCR skipped: {}", e.getMessage());
            return List.of();
        }
    }

    private List<byte[]> renderPdfPagesForOcr(PDDocument doc, int maxPages, float dpi) {
        List<byte[]> pages = new ArrayList<>();
        try {
            PDFRenderer renderer = new PDFRenderer(doc);
            int limit = Math.min(doc.getNumberOfPages(), Math.max(1, maxPages));
            for (int pageIdx = 0; pageIdx < limit; pageIdx++) {
                BufferedImage raw = null;
                BufferedImage scaled = null;
                try {
                    PDRectangle crop = doc.getPage(pageIdx).getCropBox();
                    double pageMaxPt = crop != null ? Math.max(1.0, Math.max(crop.getWidth(), crop.getHeight())) : 842.0;
                    float boundedScale = (float) Math.max(0.1, Math.min(dpi / 72.0, (double) OCR_MAX_DIMENSION / pageMaxPt));
                    raw = renderer.renderImage(pageIdx, boundedScale, ImageType.RGB);
                    BufferedImage target = raw;
                    int maxDim = Math.max(raw.getWidth(), raw.getHeight());
                    if (maxDim > OCR_MAX_DIMENSION) {
                        double downscale = (double) OCR_MAX_DIMENSION / maxDim;
                        int w = Math.max(1, (int) Math.round(raw.getWidth() * downscale));
                        int h = Math.max(1, (int) Math.round(raw.getHeight() * downscale));
                        scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                        Graphics2D g = scaled.createGraphics();
                        try {
                            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                            g.drawImage(raw, 0, 0, w, h, null);
                        } finally {
                            g.dispose();
                        }
                        target = scaled;
                    }
                    pages.add(encodeJpeg(target, 0.80f));
                } finally {
                    if (scaled != null) scaled.flush();
                    if (raw != null) raw.flush();
                }
            }
        } catch (Exception e) {
            log.debug("PDF page rasterization for Vision OCR skipped: {}", e.getMessage());
        }
        return pages;
    }

    public String extractTextViaVisionOcr(byte[] pdfBytes) {
        if (ollamaClient == null) {
            return "";
        }
        return extractTextFromRenderedPages(renderPdfPagesForOcr(pdfBytes, MAX_OCR_PAGES, OCR_RENDER_DPI));
    }

    private String extractTextFromRenderedPages(List<byte[]> pageImages) {
        if (ollamaClient == null || pageImages == null || pageImages.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        String ocrPrompt = """
            Transcribe all readable text from this Scottish Home Report page verbatim, paying special attention to:
            - Section 4 Market Value / Opinion of Value (£)
            - Gross internal floor area (m² / sq m)
            - Council Tax Band (A-H) and EPC Energy Efficiency Rating (A-G)
            - Any Single Survey Repair Category 1, 2, or 3 items and defect summaries
            Output clean plain text only.
            """;
        for (int i = 0; i < pageImages.size(); i++) {
            try {
                String b64 = Base64.getEncoder().encodeToString(pageImages.get(i));
                Map<String, Object> msg = Map.of(
                    "role", "user",
                    "content", ocrPrompt,
                    "images", List.of(b64)
                );
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("model", visionModel);
                req.put("messages", List.of(msg));
                req.put("stream", false);
                req.put("think", false);
                req.put("options", ollamaClient.buildChatOptions(0.1, 900, ollamaClient.getDefaultNumCtx()));

                JsonNode resp = ollamaClient.postChatJson(req);
                String text = resp != null ? resp.path("message").path("content").asString("").trim() : "";
                if (!text.isBlank()) {
                    out.append("--- Vision OCR Page ").append(i + 1).append(" ---\n").append(text).append("\n\n");
                }
            } catch (Exception e) {
                log.debug("Vision OCR page {}/{} skipped: {}", i + 1, pageImages.size(), e.getMessage());
            }
        }
        return normalizeExtractedText(out.toString());
    }

    private static byte[] encodeJpeg(BufferedImage img, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(32_768);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(img, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    /**
     * Extracts text using Apache PDFBox 3.x (handles Type0/CIDFonts + /ToUnicode CMaps, /ObjStm, /Predictor,
     * and detects encrypted/password-protected PDFs). Falls back to memory-capped FlateDecode stream
     * extraction ONLY when PDFBox encounters a headerless/non-standard single-stream PDF fixture.
     */
    public String extractTextFromPdfBytes(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) return "";
        if (pdfBytes.length > MAX_PDF_INPUT_BYTES) {
            throw new IllegalArgumentException("Uploaded Home Report exceeds the 25 MB size limit.");
        }

        String head = new String(pdfBytes, 0, Math.min(pdfBytes.length, 32), StandardCharsets.ISO_8859_1);
        if (!head.contains("%PDF-")) {
            String plain = new String(pdfBytes, StandardCharsets.UTF_8).trim();
            return plain.length() > MAX_EXTRACTED_CHARS ? plain.substring(0, MAX_EXTRACTED_CHARS) : plain;
        }

        // Primary extractor: Apache PDFBox 3.x
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            int totalPages = doc.getNumberOfPages();
            if (totalPages > 0) {
                stripper.setStartPage(1);
                stripper.setEndPage(Math.min(totalPages, MAX_PDF_PAGES));
            }
            String pdfBoxText = stripper.getText(doc);
            if (pdfBoxText != null && !pdfBoxText.isBlank()) {
                return normalizeExtractedText(pdfBoxText);
            }
        } catch (InvalidPasswordException encrypted) {
            throw new IllegalArgumentException("This Home Report PDF is password-protected or encrypted and cannot be analyzed automatically.");
        } catch (IOException ioEx) {
            log.debug("PDFBox structural parse failed (falling back to bounded stream extractor): {}", ioEx.getMessage());
        } catch (Exception ex) {
            log.warn("Unexpected PDFBox error (trying bounded stream fallback): {}", ex.getMessage());
        }

        // Bounded legacy FlateDecode fallback for minimal/synthetic single-stream fixtures without /Root/Catalog
        return extractTextFromLegacyFlateStreams(pdfBytes);
    }

    private static String normalizeExtractedText(String raw) {
        String normalized = raw
            .replaceAll("[ \\t]+", " ")
            .replaceAll("\\n{3,}", "\n\n")
            .trim();
        return normalized.length() > MAX_EXTRACTED_CHARS
            ? normalized.substring(0, MAX_EXTRACTED_CHARS)
            : normalized;
    }

    private static String extractTextFromLegacyFlateStreams(byte[] pdfBytes) {
        String rawIso = new String(pdfBytes, StandardCharsets.ISO_8859_1);
        StringBuilder fullText = new StringBuilder(8192);
        int remainingInflateBudget = MAX_FALLBACK_INFLATED_BYTES;

        int searchFrom = 0;
        while (searchFrom < rawIso.length() && remainingInflateBudget > 0 && fullText.length() < MAX_EXTRACTED_CHARS) {
            int streamKeyword = rawIso.indexOf("stream", searchFrom);
            if (streamKeyword < 0) break;

            if (streamKeyword >= 3 && rawIso.startsWith("end", streamKeyword - 3)) {
                searchFrom = streamKeyword + 6;
                continue;
            }

            int dataStart = streamKeyword + 6;
            if (dataStart < rawIso.length() && rawIso.charAt(dataStart) == '\r') dataStart++;
            if (dataStart < rawIso.length() && rawIso.charAt(dataStart) == '\n') dataStart++;
            else if (dataStart == streamKeyword + 6) {
                searchFrom = streamKeyword + 6;
                continue;
            }

            int endStreamIdx = rawIso.indexOf("endstream", dataStart);
            if (endStreamIdx < 0) break;

            int dataEnd = endStreamIdx;
            while (dataEnd > dataStart && (rawIso.charAt(dataEnd - 1) == '\n' || rawIso.charAt(dataEnd - 1) == '\r' || rawIso.charAt(dataEnd - 1) == ' ')) {
                dataEnd--;
            }

            String dictWindow = rawIso.substring(Math.max(0, streamKeyword - 320), streamKeyword);
            boolean isFlate = dictWindow.contains("/FlateDecode");
            boolean isImageOrFont = dictWindow.contains("/Subtype /Image")
                || dictWindow.contains("/Subtype/Image")
                || dictWindow.contains("/FontFile");

            if (!isImageOrFont && dataEnd > dataStart) {
                byte[] streamSlice = Arrays.copyOfRange(pdfBytes, dataStart, dataEnd);
                byte[] decodedBytes = isFlate ? tryInflate(streamSlice, remainingInflateBudget) : streamSlice;
                if (decodedBytes != null && decodedBytes.length > 0) {
                    remainingInflateBudget = Math.max(0, remainingInflateBudget - decodedBytes.length);
                    String content = new String(decodedBytes, StandardCharsets.ISO_8859_1);
                    if (content.contains("Tj") || content.contains("TJ") || content.contains("BT")) {
                        String decodedText = parsePdfContentStreamText(content);
                        if (!decodedText.isBlank()) {
                            fullText.append(decodedText).append('\n');
                        }
                    }
                }
            }

            searchFrom = endStreamIdx + 9;
        }

        return normalizeExtractedText(fullText.toString());
    }

    private static byte[] tryInflate(byte[] compressed, int maxOutputBytes) {
        if (maxOutputBytes <= 0 || compressed == null || compressed.length == 0) {
            return null;
        }
        int cap = Math.min(maxOutputBytes, MAX_FALLBACK_INFLATED_BYTES);
        for (boolean nowrap : new boolean[]{false, true}) {
            Inflater inflater = new Inflater(nowrap);
            try (ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(compressed.length * 3, cap))) {
                inflater.setInput(compressed);
                byte[] buf = new byte[4096];
                int guard = 0;
                while (!inflater.finished() && guard++ < 5000 && bos.size() < cap) {
                    int allowed = Math.min(buf.length, cap - bos.size());
                    int count = inflater.inflate(buf, 0, allowed);
                    if (count > 0) {
                        bos.write(buf, 0, count);
                    } else if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
                if (bos.size() > 0) {
                    return bos.toByteArray();
                }
            } catch (Exception e) {
                log.debug("FlateDecode inflate attempt failed: {}", e.getMessage());
            } finally {
                inflater.end();
            }
        }
        return null;
    }

    private static String parsePdfContentStreamText(String stream) {
        StringBuilder out = new StringBuilder(stream.length() / 2);
        int len = stream.length();
        int i = 0;
        boolean inArray = false;

        while (i < len) {
            char c = stream.charAt(i);
            if (c == '[') {
                inArray = true;
                i++;
            } else if (c == ']') {
                inArray = false;
                i++;
            } else if (c == '(') {
                int depth = 1;
                i++;
                StringBuilder lit = new StringBuilder();
                while (i < len && depth > 0) {
                    char ch = stream.charAt(i++);
                    if (ch == '\\' && i < len) {
                        char next = stream.charAt(i++);
                        switch (next) {
                            case 'n' -> lit.append('\n');
                            case 'r' -> lit.append('\r');
                            case 't' -> lit.append(' ');
                            case 'b', 'f' -> {}
                            case '(', ')', '\\' -> lit.append(next);
                            default -> {
                                if (next >= '0' && next <= '7') {
                                    StringBuilder oct = new StringBuilder().append(next);
                                    while (oct.length() < 3 && i < len && stream.charAt(i) >= '0' && stream.charAt(i) <= '7') {
                                        oct.append(stream.charAt(i++));
                                    }
                                    int code = Integer.parseInt(oct.toString(), 8);
                                    lit.append(mapPdfCharCode(code));
                                } else {
                                    lit.append(next);
                                }
                            }
                        }
                    } else if (ch == '(') {
                        depth++;
                        lit.append(ch);
                    } else if (ch == ')') {
                        depth--;
                        if (depth > 0) lit.append(ch);
                    } else {
                        lit.append(mapPdfCharCode(ch & 0xFF));
                    }
                }
                out.append(lit);
                if (!inArray) out.append(' ');
            } else if (c == '<' && (i + 1 >= len || stream.charAt(i + 1) != '<')) {
                int close = stream.indexOf('>', i + 1);
                if (close > i) {
                    String hex = stream.substring(i + 1, close).replaceAll("\\s+", "");
                    out.append(decodePdfHexString(hex));
                    if (!inArray) out.append(' ');
                    i = close + 1;
                } else {
                    i++;
                }
            } else if (inArray && (c == '-' || Character.isDigit(c))) {
                int start = i++;
                while (i < len && (Character.isDigit(stream.charAt(i)) || stream.charAt(i) == '.')) {
                    i++;
                }
                try {
                    double kern = Double.parseDouble(stream.substring(start, i));
                    if (kern < -120.0) {
                        out.append(' ');
                    }
                } catch (NumberFormatException ignored) {}
            } else if (c == 'T' && i + 1 < len) {
                char op = stream.charAt(i + 1);
                if (op == 'd' || op == 'D' || op == '*') {
                    out.append('\n');
                    i += 2;
                } else {
                    i++;
                }
            } else if (c == 'E' && i + 1 < len && stream.charAt(i + 1) == 'T') {
                out.append('\n');
                i += 2;
            } else {
                i++;
            }
        }
        return out.toString();
    }

    private static char mapPdfCharCode(int code) {
        return switch (code) {
            case 0xA3 -> '£';
            case 0xB2 -> '²';
            case 0x80 -> '€';
            case 0x95 -> '•';
            case 0x96, 0x97 -> '-';
            default -> (code >= 32 || code == '\n' || code == '\r' || code == '\t') ? (char) code : ' ';
        };
    }

    private static String decodePdfHexString(String hex) {
        if (hex.length() < 2) return "";
        if (hex.length() % 2 != 0) hex = hex + "0";
        byte[] bytes = new byte[hex.length() / 2];
        for (int idx = 0; idx < bytes.length; idx++) {
            try {
                bytes[idx] = (byte) Integer.parseInt(hex.substring(idx * 2, idx * 2 + 2), 16);
            } catch (NumberFormatException e) {
                return "";
            }
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            sb.append(mapPdfCharCode(b & 0xFF));
        }
        return sb.toString();
    }

    public HomeReportAnalysis analyzeHomeReportText(String rawText, Integer askingPriceHint) {
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("Home Report text cannot be empty.");
        }

        // 1. Deterministic Scottish RICS Single Survey & EPC extraction
        Integer hrValuation = extractMarketValuation(rawText, askingPriceHint);
        Double floorAreaSqm = extractFloorAreaSqm(rawText);
        String councilTaxBand = extractCouncilTaxBand(rawText);
        String energyBand = extractEnergyBand(rawText);
        SurveyCategoryResult catResult = extractRepairCategories(rawText);

        // 2. Optional Local LLM Enrichment via Ollama if daemon is online
        boolean llmEnriched = false;
        String summary = buildDeterministicSummary(hrValuation, floorAreaSqm, councilTaxBand, energyBand, catResult);
        List<String> repairWarnings = new ArrayList<>(catResult.warnings());

        if (ollamaClient != null) {
            try {
                if (ollamaClient.isModelInstalled(rankingModel)) {
                    HomeReportAnalysis llmResult = tryEnrichWithOllama(rawText, hrValuation, floorAreaSqm, councilTaxBand, energyBand, catResult);
                    if (llmResult != null) {
                        return llmResult;
                    }
                }
            } catch (Exception e) {
                log.debug("Home Report Ollama enrichment skipped (using deterministic parser): {}", e.getMessage());
            }
        }

        return new HomeReportAnalysis(
            hrValuation,
            floorAreaSqm,
            councilTaxBand,
            energyBand,
            catResult.cat1(),
            catResult.cat2(),
            catResult.cat3(),
            repairWarnings,
            summary,
            llmEnriched
        );
    }

    private Integer extractMarketValuation(String text, Integer askingPriceHint) {
        // Priority 1: Explicit "Market Value" / "Present Market Value" (excludes Section 3 Reinstatement Insurance!)
        List<Integer> candidates = new ArrayList<>();
        Matcher mv = MARKET_VALUE_PATTERN.matcher(text);
        while (mv.find()) {
            String contextBefore = text.substring(Math.max(0, mv.start() - 100), mv.start()).toLowerCase(Locale.ROOT);
            String matchedSpan = mv.group(0).toLowerCase(Locale.ROOT);
            if (contextBefore.contains("reinstatement") || matchedSpan.contains("reinstatement") || matchedSpan.contains("insurance")) {
                continue;
            }
            Integer parsed = parseAmount(mv.group(1));
            if (parsed != null && parsed >= 45_000 && parsed <= 15_000_000) {
                candidates.add(parsed);
            }
        }
        if (!candidates.isEmpty()) {
            return pickMostPlausibleValuation(candidates, askingPriceHint);
        }

        // Priority 2: Generic "Valuation ... £..." not preceded by insurance/reinstatement
        Matcher gv = GENERIC_VALUATION_PATTERN.matcher(text);
        while (gv.find()) {
            String contextBefore = text.substring(Math.max(0, gv.start() - 100), gv.start()).toLowerCase(Locale.ROOT);
            String matchedSpan = gv.group(0).toLowerCase(Locale.ROOT);
            if (contextBefore.contains("reinstatement") || matchedSpan.contains("reinstatement") || matchedSpan.contains("insurance")) {
                continue;
            }
            Integer parsed = parseAmount(gv.group(1));
            if (parsed != null && parsed >= 45_000 && parsed <= 15_000_000) {
                candidates.add(parsed);
            }
        }
        return candidates.isEmpty() ? null : pickMostPlausibleValuation(candidates, askingPriceHint);
    }

    private static Integer pickMostPlausibleValuation(List<Integer> candidates, Integer askingPriceHint) {
        if (askingPriceHint != null && askingPriceHint > 0) {
            return candidates.stream()
                .min(Comparator.comparingInt(v -> Math.abs(v - askingPriceHint)))
                .orElse(candidates.get(0));
        }
        return candidates.get(0);
    }

    private Double extractFloorAreaSqm(String text) {
        Matcher m = FLOOR_AREA_PATTERN.matcher(text);
        if (m.find()) {
            try {
                double val = Double.parseDouble(m.group(1));
                if (val >= 28.0 && val <= 1_200.0) {
                    return Math.round(val * 10.0) / 10.0;
                }
            } catch (NumberFormatException ignored) {}
        }
        Matcher gm = GENERIC_SQM_PATTERN.matcher(text);
        while (gm.find()) {
            try {
                double val = Double.parseDouble(gm.group(1));
                if (val >= 35.0 && val <= 900.0) {
                    return Math.round(val * 10.0) / 10.0;
                }
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private String extractCouncilTaxBand(String text) {
        Matcher explicitLower = COUNCIL_TAX_EXPLICIT_LOWER_PATTERN.matcher(text);
        if (explicitLower.find()) {
            return explicitLower.group(1).toUpperCase(Locale.ROOT);
        }
        Matcher m = COUNCIL_TAX_PATTERN.matcher(text);
        if (m.find()) {
            return m.group(1).toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private String extractEnergyBand(String text) {
        Matcher m = EPC_BAND_PATTERN.matcher(text);
        while (m.find()) {
            int lineStart = Math.max(0, text.lastIndexOf('\n', m.start()) + 1);
            int lineEnd = text.indexOf('\n', m.end());
            if (lineEnd < 0) lineEnd = text.length();
            int winStart = Math.max(lineStart, m.start() - 25);
            int winEnd = Math.min(lineEnd, m.end() + 30);
            String window = text.substring(winStart, winEnd);
            if (EPC_SCALE_BOILERPLATE_PATTERN.matcher(window).find()) {
                continue;
            }
            return m.group(1).toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private record SurveyCategoryResult(int cat1, int cat2, int cat3, List<String> warnings) {}

    private SurveyCategoryResult extractRepairCategories(String text) {
        Map<String, Integer> sectionSeverity = new LinkedHashMap<>();
        int unattributedCat1 = 0;
        int unattributedCat2 = 0;
        int unattributedCat3 = 0;
        Map<String, String> cat3WarningBySection = new LinkedHashMap<>();
        Map<String, String> cat2WarningBySection = new LinkedHashMap<>();
        Set<String> unattributedCat3Warnings = new LinkedHashSet<>();
        Set<String> unattributedCat2Warnings = new LinkedHashSet<>();

        // 1. Scan explicit "Repair category: 1/2/3" occurrences (excluding RICS Page 2 boilerplate legend definitions)
        Matcher explicitMatcher = EXPLICIT_REPAIR_CATEGORY_PATTERN.matcher(text);
        while (explicitMatcher.find()) {
            if (isInsideLegendBoilerplate(text, explicitMatcher.start(), explicitMatcher.end())) {
                continue;
            }
            String digit = explicitMatcher.group(1);
            int catLevel = Integer.parseInt(digit);
            int beforeStart = Math.max(0, explicitMatcher.start() - 140);
            String beforeWindow = text.substring(beforeStart, explicitMatcher.start());
            String section = findClosestPrecedingSection(beforeWindow);
            String secKey = section != null ? canonicalSectionKey(section) : null;

            if (secKey != null) {
                sectionSeverity.merge(secKey, catLevel, Math::max);
            } else {
                switch (catLevel) {
                    case 1 -> unattributedCat1++;
                    case 2 -> unattributedCat2++;
                    case 3 -> unattributedCat3++;
                }
            }

            if (catLevel == 2 || catLevel == 3) {
                int winEnd = Math.min(text.length(), explicitMatcher.end() + 220);
                String afterCat = truncateRepairNote(text.substring(explicitMatcher.end(), winEnd))
                    .replaceAll("\\s+", " ")
                    .trim();
                if (afterCat.length() > 140) {
                    afterCat = afterCat.substring(0, 137) + "...";
                }
                String prefix = catLevel == 3 ? "[Cat 3 Urgent]" : "[Cat 2 Repair]";
                String label = (section != null ? (prefix + " " + section + (afterCat.isBlank() ? "" : ": " + afterCat)) : (prefix + " " + afterCat)).trim();
                if (secKey != null) {
                    if (catLevel == 3) {
                        cat2WarningBySection.remove(secKey);
                        cat3WarningBySection.putIfAbsent(secKey, label);
                    } else if (!cat3WarningBySection.containsKey(secKey)) {
                        cat2WarningBySection.putIfAbsent(secKey, label);
                    }
                } else if (catLevel == 3) {
                    unattributedCat3Warnings.add(label);
                } else {
                    unattributedCat2Warnings.add(label);
                }
            }
        }

        // 2. Scan known Scottish RICS Single Survey table rows without double-counting sections counted in Pass 1
        for (SectionRowPattern entry : SINGLE_SURVEY_ROW_PATTERNS) {
            String sec = entry.section();
            Matcher rm = entry.pattern().matcher(text);
            while (rm.find()) {
                if (isInsideLegendBoilerplate(text, rm.start(), rm.end())) {
                    continue;
                }
                String secKey = canonicalSectionKey(sec);
                String digit = rm.group(1);
                int catLevel = Integer.parseInt(digit);
                String note = rm.group(2) != null ? rm.group(2).replaceAll("\\s+", " ").trim() : "";

                if (!sectionSeverity.containsKey(secKey)) {
                    sectionSeverity.put(secKey, catLevel);
                }

                if (catLevel == 2 || catLevel == 3) {
                    if (catLevel == 3) {
                        cat2WarningBySection.remove(secKey);
                        if (!cat3WarningBySection.containsKey(secKey)) {
                            cat3WarningBySection.put(secKey, ("[Cat 3 Urgent] " + sec + (note.isBlank() ? "" : ": " + note)).trim());
                        }
                    } else if (!cat3WarningBySection.containsKey(secKey) && !cat2WarningBySection.containsKey(secKey)) {
                        cat2WarningBySection.put(secKey, ("[Cat 2 Repair] " + sec + (note.isBlank() ? "" : ": " + note)).trim());
                    }
                }
                break;
            }
        }

        int cat1 = unattributedCat1;
        int cat2 = unattributedCat2;
        int cat3 = unattributedCat3;
        for (int sev : sectionSeverity.values()) {
            switch (sev) {
                case 1 -> cat1++;
                case 2 -> cat2++;
                case 3 -> cat3++;
            }
        }

        // Prioritize ALL [Cat 3 Urgent] warnings first ahead of display cap
        List<String> orderedWarnings = new ArrayList<>(cat3WarningBySection.values());
        orderedWarnings.addAll(unattributedCat3Warnings);
        for (String w : cat2WarningBySection.values()) {
            if (orderedWarnings.size() >= MAX_WARNINGS_DISPLAY) {
                break;
            }
            orderedWarnings.add(w);
        }
        for (String w : unattributedCat2Warnings) {
            if (orderedWarnings.size() >= MAX_WARNINGS_DISPLAY) {
                break;
            }
            orderedWarnings.add(w);
        }

        return new SurveyCategoryResult(cat1, cat2, cat3, orderedWarnings);
    }

    private static boolean isInsideLegendBoilerplate(String text, int matchStart, int matchEnd) {
        int lineStart = Math.max(0, text.lastIndexOf('\n', matchStart) + 1);
        int lineEnd = text.indexOf('\n', matchEnd);
        if (lineEnd < 0) {
            lineEnd = text.length();
        } else {
            // Peek at most one immediately wrapped continuation line (not across blank lines)
            int nextNl = text.indexOf('\n', lineEnd + 1);
            int wrappedEnd = nextNl >= 0 ? nextNl : text.length();
            if (wrappedEnd - lineEnd > 1 && text.charAt(lineEnd + 1) != '\n' && wrappedEnd - lineStart <= 240) {
                lineEnd = wrappedEnd;
            }
        }
        String sameLineBefore = text.substring(lineStart, matchStart);
        if (findClosestPrecedingSection(sameLineBefore) != null) {
            return false;
        }
        String window = text.substring(lineStart, Math.min(lineEnd, matchEnd + 200));
        return LEGEND_BOILERPLATE_PATTERN.matcher(window).find();
    }

    private static String canonicalSectionKey(String section) {
        return section == null ? "" : section.toLowerCase(Locale.ROOT).trim();
    }

    private static String findClosestPrecedingSection(String beforeWindow) {
        String lower = beforeWindow.toLowerCase(Locale.ROOT);
        String bestSection = null;
        int bestIdx = -1;
        for (String sec : SINGLE_SURVEY_SECTIONS) {
            int idx = lower.lastIndexOf(sec.toLowerCase(Locale.ROOT));
            if (idx >= 0 && (idx > bestIdx || (idx == bestIdx && bestSection != null && sec.length() > bestSection.length()))) {
                bestIdx = idx;
                bestSection = sec;
            }
        }
        return bestSection;
    }

    private static String truncateRepairNote(String rawAfter) {
        if (rawAfter == null || rawAfter.isEmpty()) {
            return "";
        }
        String lower = rawAfter.toLowerCase(Locale.ROOT);
        int cut = rawAfter.length();

        int nextCat = lower.indexOf("repair category");
        if (nextCat >= 0 && nextCat < cut) {
            cut = nextCat;
        }
        int firstNewline = rawAfter.indexOf('\n');
        if (firstNewline >= 0) {
            String firstLine = rawAfter.substring(0, firstNewline).trim();
            if (!firstLine.isEmpty()) {
                cut = Math.min(cut, firstNewline);
            } else {
                int secondNewline = rawAfter.indexOf('\n', firstNewline + 1);
                if (secondNewline >= 0) {
                    cut = Math.min(cut, secondNewline);
                }
            }
        }
        for (String sec : SINGLE_SURVEY_SECTIONS) {
            int secIdx = lower.indexOf(sec.toLowerCase(Locale.ROOT));
            if (secIdx > 0 && secIdx < cut) {
                cut = secIdx;
            }
        }
        return rawAfter.substring(0, cut);
    }

    private static String buildDeterministicSummary(
            Integer hrValuation,
            Double floorAreaSqm,
            String councilTaxBand,
            String energyBand,
            SurveyCategoryResult cat) {
        List<String> parts = new ArrayList<>();
        if (hrValuation != null) {
            parts.add("Home Report Market Valuation: £" + String.format(Locale.ROOT, "%,d", hrValuation));
        }
        if (floorAreaSqm != null) {
            parts.add("Internal Floor Area: " + floorAreaSqm + " m²");
        }
        if (councilTaxBand != null) {
            parts.add("Council Tax Band " + councilTaxBand);
        }
        if (energyBand != null) {
            parts.add("EPC Band " + energyBand);
        }
        if (cat.cat3() > 0) {
            parts.add("⚠ " + cat.cat3() + " Category 3 urgent repair item(s) & " + cat.cat2() + " Category 2 item(s)");
        } else if (cat.cat2() > 0) {
            parts.add(cat.cat2() + " Category 2 future maintenance item(s), 0 Category 3 urgent defects");
        } else if (cat.cat1() > 0) {
            parts.add("Clean Single Survey (" + cat.cat1() + " Category 1 items, 0 Category 2/3 warnings)");
        }
        return parts.isEmpty()
            ? "Parsed Scottish Home Report extract."
            : String.join(" • ", parts) + ".";
    }

    public static String buildTargetedLlmExtract(String rawText, int maxChars) {
        if (rawText == null) return "";
        if (rawText.length() <= maxChars) {
            return rawText;
        }
        StringBuilder sb = new StringBuilder(maxChars);
        int headLen = Math.min(4_000, maxChars / 3);
        sb.append(rawText, 0, headLen);

        int maxBodyOffset = maxChars - 2_000;
        int usedChars = sb.length();
        List<int[]> chosenIntervals = new ArrayList<>();
        usedChars = collectAnchorIntervals(rawText, headLen, HIGH_PRIORITY_SECTION_ANCHOR_PATTERN, maxBodyOffset, usedChars, chosenIntervals);
        collectAnchorIntervals(rawText, headLen, TARGETED_SECTION_ANCHOR_PATTERN, maxBodyOffset, usedChars, chosenIntervals);

        chosenIntervals.sort(Comparator.comparingInt(iv -> iv[0]));
        int coveredUntil = headLen;
        for (int[] iv : chosenIntervals) {
            int s = Math.max(coveredUntil, iv[0]);
            int e = iv[1];
            if (e <= s) continue;
            if (sb.length() + (e - s) + 5 > maxBodyOffset) {
                break;
            }
            sb.append("\n...\n").append(rawText, s, e);
            coveredUntil = e;
        }

        int tailBudget = maxChars - sb.length() - 6;
        if (tailBudget > 200 && rawText.length() > coveredUntil) {
            int tailStart = Math.max(coveredUntil, rawText.length() - tailBudget);
            sb.append("\n...\n").append(rawText, tailStart, rawText.length());
        }
        return sb.length() > maxChars ? sb.substring(0, maxChars) : sb.toString();
    }

    private static int collectAnchorIntervals(
            String rawText,
            int minStart,
            Pattern anchorPattern,
            int maxTotalChars,
            int currentChars,
            List<int[]> intervals) {
        Matcher anchor = anchorPattern.matcher(rawText);
        while (anchor.find() && currentChars < maxTotalChars) {
            int s = Math.max(minStart, anchor.start() - 180);
            int e = Math.min(rawText.length(), anchor.end() + 420);
            if (e <= s) continue;
            boolean overlaps = false;
            for (int[] existing : intervals) {
                if (s < existing[1] && e > existing[0]) {
                    overlaps = true;
                    break;
                }
            }
            if (overlaps) continue;
            int cost = (e - s) + 5;
            if (currentChars + cost > maxTotalChars) {
                break;
            }
            intervals.add(new int[]{s, e});
            currentChars += cost;
        }
        return currentChars;
    }

    public static Map<String, Object> homeReportJsonSchema() {
        Map<String, Object> nullableInt = Map.of("type", List.of("integer", "null"));
        Map<String, Object> nullableNum = Map.of("type", List.of("number", "null"));
        Map<String, Object> nullableStr = Map.of("type", List.of("string", "null"));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("homeReportValuationGbp", nullableInt);
        props.put("floorAreaSqm", nullableNum);
        props.put("councilTaxBand", nullableStr);
        props.put("energyBand", nullableStr);
        props.put("category2Count", Map.of("type", "integer"));
        props.put("category3Count", Map.of("type", "integer"));
        props.put("repairWarnings", Map.of("type", "array", "items", Map.of("type", "string")));
        props.put("summary", Map.of("type", "string"));
        return Map.of("type", "object", "properties", props, "required", new ArrayList<>(props.keySet()));
    }

    private HomeReportAnalysis tryEnrichWithOllama(
            String rawText,
            Integer regexHrVal,
            Double regexSqm,
            String regexTaxBand,
            String regexEpc,
            SurveyCategoryResult catResult) {
        String targetedExtract = buildTargetedLlmExtract(rawText, 14_000);
        String prompt = """
            You are an expert Scottish property solicitor & surveyor assistant reviewing a Scottish Home Report (Single Survey & Energy Report).
            Extract accurate figures into strict JSON:
            {
              "homeReportValuationGbp": integer or null (Section 4 Market Value ONLY, NEVER Section 3 insurance reinstatement cost),
              "floorAreaSqm": number or null (gross internal floor area in m2),
              "councilTaxBand": "A".."H" or null,
              "energyBand": "A".."G" or null,
              "category2Count": integer,
              "category3Count": integer,
              "repairWarnings": ["[Cat 3 Urgent] Section: summary", "[Cat 2 Repair] Section: summary"],
              "summary": "2-sentence buyer executive summary highlighting valuation, condition, and key survey risks"
            }

            HOME REPORT TEXT:
            """ + targetedExtract;

        int numCtx = ollamaClient.getDefaultNumCtx();
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("model", rankingModel);
        req.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        req.put("format", homeReportJsonSchema());
        req.put("stream", false);
        req.put("think", false);
        req.put("keep_alive", "30m");
        req.put("options", ollamaClient.buildChatOptions(0.1, 600, numCtx));

        JsonNode resp = ollamaClient.postChatJson(req);
        if (resp == null || resp.isMissingNode()) {
            return null;
        }
        String content = OllamaPromptTemplates.extractCleanJsonObject(resp.path("message").path("content").asString(""));
        if (content.isBlank()) return null;

        JsonNode parsed = objectMapper.readTree(content);
        if (parsed == null || !parsed.isObject()) return null;

        Integer llmVal = safeJsonInt(parsed.path("homeReportValuationGbp"));
        Double llmSqm = safeJsonDouble(parsed.path("floorAreaSqm"));
        String llmTax = normalizeValidatedBand(parsed.path("councilTaxBand").asString(""), "[A-H]");
        String llmEpc = normalizeValidatedBand(parsed.path("energyBand").asString(""), "[A-G]");
        Integer parsedCat2 = safeJsonInt(parsed.path("category2Count"));
        Integer parsedCat3 = safeJsonInt(parsed.path("category3Count"));
        int llmCat2 = parsedCat2 != null && parsedCat2 >= 0 ? parsedCat2 : catResult.cat2();
        int llmCat3 = parsedCat3 != null && parsedCat3 >= 0 ? parsedCat3 : catResult.cat3();
        String llmSummary = parsed.path("summary").asString("");

        boolean deterministicHasSurveyCounts = (catResult.cat1() + catResult.cat2() + catResult.cat3()) > 0;
        List<String> mergedWarnings = new ArrayList<>(catResult.warnings());
        JsonNode warnNode = parsed.path("repairWarnings");
        if (!deterministicHasSurveyCounts && warnNode.isArray() && mergedWarnings.isEmpty()) {
            List<String> llmCat3Warnings = new ArrayList<>();
            List<String> llmOtherWarnings = new ArrayList<>();
            for (JsonNode w : warnNode) {
                String ws = w.asString("").trim();
                if (ws.isBlank()) continue;
                if (ws.toLowerCase(Locale.ROOT).contains("cat 3")) {
                    llmCat3Warnings.add(ws);
                } else {
                    llmOtherWarnings.add(ws);
                }
            }
            mergedWarnings.addAll(llmCat3Warnings);
            for (String w : llmOtherWarnings) {
                if (mergedWarnings.size() >= MAX_WARNINGS_DISPLAY) break;
                mergedWarnings.add(w);
            }
            if (mergedWarnings.size() > MAX_WARNINGS_DISPLAY) {
                mergedWarnings = new ArrayList<>(mergedWarnings.subList(0, MAX_WARNINGS_DISPLAY));
            }
        }

        Integer finalVal = regexHrVal != null ? regexHrVal : (llmVal != null && llmVal >= 40_000 && llmVal <= 15_000_000 ? llmVal : null);
        Double finalSqm = regexSqm != null ? regexSqm : (llmSqm != null && llmSqm >= 25.0 && llmSqm <= 1_500.0 ? llmSqm : null);
        String finalTax = regexTaxBand != null ? regexTaxBand : llmTax;
        String finalEpc = regexEpc != null ? regexEpc : llmEpc;
        int finalCat2 = deterministicHasSurveyCounts ? catResult.cat2() : llmCat2;
        int finalCat3 = deterministicHasSurveyCounts ? catResult.cat3() : llmCat3;

        SurveyCategoryResult effectiveCatResult = new SurveyCategoryResult(
            catResult.cat1(), finalCat2, finalCat3, mergedWarnings
        );
        return new HomeReportAnalysis(
            finalVal,
            finalSqm,
            finalTax,
            finalEpc,
            catResult.cat1(),
            finalCat2,
            finalCat3,
            mergedWarnings,
            !llmSummary.isBlank() ? llmSummary : buildDeterministicSummary(finalVal, finalSqm, finalTax, finalEpc, effectiveCatResult),
            true
        );
    }

    private static String normalizeValidatedBand(String raw, String regex) {
        if (raw == null || raw.isBlank()) return null;
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (norm.startsWith("BAND ")) {
            norm = norm.substring(5).trim();
        }
        return norm.matches(regex) ? norm : null;
    }

    private static Integer safeJsonInt(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) return node.asInt();
        String raw = node.asString("").replace(",", "").replace("£", "").trim();
        if (raw.isEmpty()) return null;
        try {
            return (int) Math.round(Double.parseDouble(raw));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double safeJsonDouble(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) return node.asDouble();
        String raw = node.asString("").replace(",", "").trim();
        if (raw.isEmpty()) return null;
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseAmount(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Integer.parseInt(raw.replace(",", "").trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
