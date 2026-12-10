package com.glasgow.propertyagent.service.ai;

import com.appplatform.ai.WebFetchResult;
import com.appplatform.ai.WebFetchService;
import com.appplatform.ai.WebSearchHit;
import com.appplatform.ai.WebSearchResult;
import com.appplatform.ai.WebSearchService;
import jakarta.annotation.PreDestroy;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Lightweight internet access for the chat assistant (web search + page fetch).
 * Enforces streaming 2 MB response size caps and SSRF protection across IPv4/IPv6 ULA/CGNAT/loopback/link-local ranges (B4-10).
 */
@Slf4j
@Component
public class WebSearchClient {

    private static final int MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern RESULT_LINK = Pattern.compile(
        "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern RESULT_SNIPPET = Pattern.compile(
        "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);

    public record WebResult(String title, String url, String snippet) {}

    private final boolean enabled;
    private final int maxPageChars;
    private final WebSearchService sharedSearchService;
    private final WebFetchService sharedFetchService;
    private volatile HttpClient httpClient;

    public WebSearchClient(boolean enabled, int maxPageChars) {
        this(enabled, maxPageChars, null, null);
    }

    @Autowired
    public WebSearchClient(
            @Value("${property-agent.chat.web-search-enabled:true}") boolean enabled,
            @Value("${property-agent.chat.max-page-chars:5000}") int maxPageChars,
            @Autowired(required = false) WebSearchService sharedSearchService,
            @Autowired(required = false) WebFetchService sharedFetchService) {
        this.enabled = enabled;
        this.maxPageChars = Math.max(500, maxPageChars);
        this.sharedSearchService = sharedSearchService;
        this.sharedFetchService = sharedFetchService;
    }

    @PreDestroy
    public void shutdown() {
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (Exception e) {
                log.debug("Error closing WebSearchClient HttpClient: {}", e.getMessage());
            }
        }
    }

    public boolean isEnabled() {
        return enabled && (sharedSearchService == null || sharedSearchService.isEnabled());
    }

    private HttpClient client() {
        HttpClient c = httpClient;
        if (c == null) {
            synchronized (this) {
                c = httpClient;
                if (c == null) {
                    c = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(8))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
                    httpClient = c;
                }
            }
        }
        return c;
    }

    public List<WebResult> search(String query, int limit) throws Exception {
        if (!isEnabled()) throw new IllegalStateException("Web search is disabled");
        if (sharedSearchService != null) {
            WebSearchResult res = sharedSearchService.search(query, limit);
            if (!res.success()) {
                throw new IllegalStateException(res.error() != null ? res.error() : "Search provider unavailable");
            }
            List<WebResult> mapped = new ArrayList<>(res.hits().size());
            for (WebSearchHit hit : res.hits()) {
                mapped.add(new WebResult(hit.title(), hit.url(), hit.snippet()));
            }
            return mapped;
        }
        String body = "q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&kl=uk-en";
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://html.duckduckgo.com/html/"))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<InputStream> resp = client().send(req, HttpResponse.BodyHandlers.ofInputStream());
        String html;
        try (InputStream in = resp.body()) {
            html = readBoundedUtf8(in, MAX_HTTP_RESPONSE_BYTES);
        }
        if (resp.statusCode() != 200 || html.contains("anomaly-modal") || html.toLowerCase().contains("unusual traffic")) {
            throw new IllegalStateException("Search provider unavailable or rate-limited (HTTP " + resp.statusCode() + ")");
        }
        return parseResults(html, limit);
    }

    public static List<WebResult> parseResults(String html, int limit) {
        if (html == null || html.isBlank()) {
            return List.of();
        }
        int cap = Math.max(1, limit);
        List<WebResult> out = new ArrayList<>();
        Document doc = Jsoup.parse(html);
        for (Element container : doc.select(".result, .web-result, .results_links")) {
            Element linkEl = container.selectFirst("a.result__a");
            if (linkEl == null) continue;
            String url = unwrapRedirect(linkEl.attr("href"));
            String title = linkEl.text().replaceAll("\\s+", " ").trim();
            if (url.isBlank() || title.isBlank()) continue;
            Element snippetEl = container.selectFirst(".result__snippet");
            String snippet = snippetEl != null ? snippetEl.text().replaceAll("\\s+", " ").trim() : "";
            out.add(new WebResult(title, url, snippet));
            if (out.size() >= cap) {
                return out;
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        // Minimal structural fallback when flat test fixtures lack outer .result wrapper divs
        for (Element linkEl : doc.select("a.result__a")) {
            String url = unwrapRedirect(linkEl.attr("href"));
            String title = linkEl.text().replaceAll("\\s+", " ").trim();
            if (url.isBlank() || title.isBlank()) continue;
            String snippet = "";
            Element sibling = linkEl.parent() != null ? linkEl.parent().parent() : null;
            if (sibling != null) {
                Element snippetEl = sibling.selectFirst(".result__snippet");
                if (snippetEl != null) {
                    snippet = snippetEl.text().replaceAll("\\s+", " ").trim();
                }
            }
            out.add(new WebResult(title, url, snippet));
            if (out.size() >= cap) break;
        }
        return out;
    }

    private static String unwrapRedirect(String href) {
        String h = href.replace("&amp;", "&");
        int idx = h.indexOf("uddg=");
        if (idx >= 0) {
            String enc = h.substring(idx + 5);
            int amp = enc.indexOf('&');
            if (amp >= 0) enc = enc.substring(0, amp);
            try {
                return URLDecoder.decode(enc, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                return enc;
            }
        }
        if (h.startsWith("//")) return "https:" + h;
        return h;
    }

    public String fetchPageText(String url) throws Exception {
        if (!enabled || (sharedFetchService != null && !sharedFetchService.isEnabled())) {
            throw new IllegalStateException("Web access is disabled");
        }
        URI currentUri = URI.create(url.trim());
        if (sharedFetchService != null) {
            assertPublicHttpUri(currentUri);
            WebFetchResult res = sharedFetchService.fetch(currentUri.toString(), maxPageChars);
            if (!res.success()) {
                throw new IllegalStateException(res.error() != null ? res.error() : "Page fetch failed");
            }
            String title = res.title() != null ? res.title().trim() : "";
            return title.isEmpty() ? res.text() : (title + "\n\n" + res.text());
        }
        HttpResponse<InputStream> resp = null;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            assertPublicHttpUri(currentUri);
            HttpRequest req = HttpRequest.newBuilder(currentUri)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,text/plain")
                .GET()
                .build();
            resp = client().send(req, HttpResponse.BodyHandlers.ofInputStream());
            int status = resp.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                resp.body().close();
                if (hop == MAX_REDIRECTS) {
                    throw new IllegalStateException("Too many HTTP redirects (> " + MAX_REDIRECTS + ")");
                }
                String location = resp.headers().firstValue("Location")
                    .orElseThrow(() -> new IllegalStateException("Redirect HTTP " + status + " missing Location header"));
                currentUri = resolveAndValidateRedirect(currentUri, location);
                continue;
            }
            break;
        }
        if (resp == null || resp.statusCode() >= 400) {
            if (resp != null) resp.body().close();
            throw new IllegalStateException("Page returned HTTP " + (resp == null ? 0 : resp.statusCode()));
        }
        String ct = resp.headers().firstValue("Content-Type").orElse("");
        if (!isAllowedContentType(ct)) {
            resp.body().close();
            throw new IllegalStateException("Unsupported Content-Type for web page extraction: " + ct);
        }
        String rawBody;
        try (InputStream in = resp.body()) {
            rawBody = readBoundedUtf8(in, MAX_HTTP_RESPONSE_BYTES);
        }
        String text = cleanText(stripNonContent(rawBody));
        return text.length() > maxPageChars ? text.substring(0, maxPageChars) + " …[truncated]" : text;
    }

    public static boolean isAllowedContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return true;
        }
        String ct = contentType.toLowerCase(java.util.Locale.ROOT);
        return ct.contains("text/html") || ct.contains("text/plain") || ct.contains("application/xhtml+xml");
    }

    public static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16_384);
        byte[] buf = new byte[8192];
        int total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            int remaining = maxBytes - total;
            if (remaining <= 0) {
                break;
            }
            int toWrite = Math.min(r, remaining);
            bos.write(buf, 0, toWrite);
            total += toWrite;
        }
        return bos.toString(StandardCharsets.UTF_8);
    }

    /** Resolves a redirect Location header against baseUri and enforces the SSRF public-host check on the target. */
    public static URI resolveAndValidateRedirect(URI baseUri, String locationHeader) throws Exception {
        if (locationHeader == null || locationHeader.isBlank()) {
            throw new IllegalArgumentException("Empty redirect Location header");
        }
        URI target = baseUri.resolve(locationHeader.trim());
        assertPublicHttpUri(target);
        return target;
    }

    /** SSRF guard: only public http(s) hosts may be fetched on the model's behalf. */
    public static void assertPublicHttpUri(URI uri) throws Exception {
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Only http/https URLs are allowed");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("Invalid URL host");
        int port = uri.getPort();
        if (port != -1 && port != 80 && port != 443) {
            throw new IllegalArgumentException("Only default web ports (80/443) are allowed");
        }
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (isNonPublicAddress(addr)) {
                throw new IllegalArgumentException("Refusing to fetch non-public address: " + host);
            }
        }
    }

    public static boolean isNonPublicAddress(InetAddress addr) {
        if (addr == null) return true;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (addr instanceof Inet6Address && raw.length == 16) {
            // IPv6 Unique Local Address (fc00::/7)
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // Check IPv4-mapped IPv6 address (::ffff:w.x.y.z)
            boolean isV4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) { isV4Mapped = false; break; }
            }
            if (isV4Mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return isNonPublicIpv4(Arrays.copyOfRange(raw, 12, 16));
            }
            int b0 = raw[0] & 0xFF, b1 = raw[1] & 0xFF, b2 = raw[2] & 0xFF, b3 = raw[3] & 0xFF;
            boolean first12Zero = true;
            for (int i = 0; i < 12; i++) {
                if (raw[i] != 0) { first12Zero = false; break; }
            }
            // IPv4-compatible ::/96 (also covers :: and ::1)
            if (first12Zero) {
                return true;
            }
            // NAT64 64:ff9b::/96 embeds an IPv4 address in the last 4 bytes
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
                boolean midZero = true;
                for (int i = 4; i < 12; i++) {
                    if (raw[i] != 0) { midZero = false; break; }
                }
                if (midZero) {
                    return isNonPublicIpv4(Arrays.copyOfRange(raw, 12, 16));
                }
            }
            // NAT64 local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && raw[4] == 0x00 && raw[5] == 0x01) {
                return true;
            }
            // 6to4 2002::/16 embeds an IPv4 address in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                return isNonPublicIpv4(Arrays.copyOfRange(raw, 2, 6));
            }
            // Teredo 2001:0000::/32, benchmarking 2001:2::/48, documentation 2001:db8::/32, discard 100::/64
            if (b0 == 0x20 && b1 == 0x01 && ((b2 == 0x00 && b3 == 0x00) || (b2 == 0x0D && b3 == 0xB8)
                    || (b2 == 0x00 && b3 == 0x02 && raw[4] == 0x00 && raw[5] == 0x00))) {
                return true;
            }
            if (b0 == 0x01 && b1 == 0x00 && b2 == 0 && b3 == 0 && raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0) {
                return true;
            }
            return false;
        }
        if (addr instanceof Inet4Address || raw.length == 4) {
            return isNonPublicIpv4(raw);
        }
        return false;
    }

    private static boolean isNonPublicIpv4(byte[] b) {
        if (b == null || b.length != 4) return true;
        int o0 = b[0] & 0xFF;
        int o1 = b[1] & 0xFF;
        int o2 = b[2] & 0xFF;
        // 0.0.0.0/8 ("this network"), 127.0.0.0/8, 10.0.0.0/8, 169.254.0.0/16
        if (o0 == 0 || o0 == 10 || o0 == 127) return true;
        // Reserved 240.0.0.0/4 (including 255.255.255.255 broadcast)
        if (o0 >= 240) return true;
        if (o0 == 169 && o1 == 254) return true;
        if (o0 == 192 && o1 == 168) return true;
        if (o0 == 172 && (o1 >= 16 && o1 <= 31)) return true;
        // IETF protocol assignments 192.0.0.0/24 and documentation ranges
        if (o0 == 192 && o1 == 0 && (o2 == 0 || o2 == 2)) return true;
        if (o0 == 198 && o1 == 51 && o2 == 100) return true;
        if (o0 == 203 && o1 == 0 && o2 == 113) return true;
        // CGNAT 100.64.0.0/10
        if (o0 == 100 && (o1 >= 64 && o1 <= 127)) return true;
        // Benchmarking 198.18.0.0/15
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return true;
        return false;
    }

    private static String stripNonContent(String html) {
        if (html == null || html.isBlank()) return "";
        Document doc = Jsoup.parse(html);
        doc.select("script, style, nav, footer, noscript").remove();
        return doc.body() != null ? doc.body().text() : doc.text();
    }

    private static String cleanText(String text) {
        if (text == null) return "";
        return text.replaceAll("\\s+", " ").trim();
    }
}
