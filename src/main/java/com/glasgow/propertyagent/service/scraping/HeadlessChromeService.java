package com.glasgow.propertyagent.service.scraping;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * IMP-02 / B4-06: Persistent warm Headless Chrome service via Chrome DevTools Protocol (CDP)
 * with ReadWriteLock coordination, CSWSH-safe loopback websocket handling, bounded --dump-dom stdout,
 * and reliable Windows profile cleanup after process exit.
 */
@Service
public class HeadlessChromeService {

    private static final Logger log = LoggerFactory.getLogger(HeadlessChromeService.class);
    private static final int MAX_DUMP_DOM_BYTES = 15 * 1024 * 1024;
    private static final int MAX_CDP_PAGES_BEFORE_RECYCLE = 120;
    private static final long IDLE_SHUTDOWN_MINUTES = 5L;

    private final ObjectMapper objectMapper;

    @Value("${property-agent.chrome.path:${property.agent.chrome-path:}}")
    private String configuredChromePath;

    @Value("${property-agent.chrome.persistent-cdp:true}")
    private boolean persistentCdpEnabled = true;

    @Value("${property-agent.chrome.user-agent:}")
    private String chromeUserAgentOverride = "";

    private String resolvedChromePath;
    private boolean chromeAvailable;

    private final ReentrantReadWriteLock cdpRwLock = new ReentrantReadWriteLock();
    private final AtomicInteger cdpPagesServed = new AtomicInteger(0);
    private final ScheduledExecutorService idleShutdownExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chrome-cdp-idle-reaper");
        t.setDaemon(true);
        return t;
    });
    private final AtomicReference<ScheduledFuture<?>> idleShutdownTask = new AtomicReference<>();
    private volatile Process warmChromeProcess;
    private volatile int warmDebugPort = -1;
    private volatile Path warmProfileDir;
    private volatile HttpClient cdpHttpClient;

    public HeadlessChromeService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        resolvedChromePath = detectChromeExecutable();
        chromeAvailable = (resolvedChromePath != null);
        if (chromeAvailable) {
            log.info("Headless Chrome detected & ready (persistent CDP={}): {}", persistentCdpEnabled, resolvedChromePath);
        } else {
            log.warn("Headless Chrome not found on system. Rightmove scraping requires Google Chrome.");
        }
    }

    @PreDestroy
    public void shutdown() {
        ScheduledFuture<?> task = idleShutdownTask.getAndSet(null);
        if (task != null) {
            task.cancel(false);
        }
        idleShutdownExecutor.shutdownNow();
        stopWarmChrome();
        if (cdpHttpClient != null) {
            try {
                cdpHttpClient.close();
            } catch (Exception e) {
                log.debug("Error closing Chrome CDP HttpClient: {}", e.getMessage());
            }
        }
    }

    public boolean isChromeAvailable() {
        return chromeAvailable;
    }

    public String getResolvedChromePath() {
        return resolvedChromePath;
    }

    public List<String> buildWarmChromeLaunchCommand(int debugPort, Path profileDir) {
        List<String> cmd = new ArrayList<>();
        cmd.add(resolvedChromePath != null ? resolvedChromePath : "chrome");
        cmd.add("--headless=new");
        cmd.add("--remote-debugging-port=" + debugPort);
        cmd.add("--remote-debugging-address=127.0.0.1");
        cmd.add("--user-data-dir=" + profileDir.toAbsolutePath());
        if (chromeUserAgentOverride != null && !chromeUserAgentOverride.isBlank()) {
            cmd.add("--user-agent=" + chromeUserAgentOverride.trim());
        }
        cmd.add("--blink-settings=imagesEnabled=false");
        cmd.add("--disable-gpu");
        if (shouldUseNoSandbox()) {
            cmd.add("--no-sandbox");
            cmd.add("--disable-dev-shm-usage");
        }
        cmd.add("--disable-extensions");
        cmd.add("--disable-background-networking");
        cmd.add("--disable-sync");
        cmd.add("--no-first-run");
        cmd.add("--mute-audio");
        cmd.add("--disk-cache-size=1");
        cmd.add("--media-cache-size=1");
        cmd.add("--disable-crash-reporter");
        cmd.add("--window-size=1920,1080");
        cmd.add("about:blank");
        return cmd;
    }

    private static boolean shouldUseNoSandbox() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac")) {
            return false;
        }
        return Files.exists(Path.of("/.dockerenv")) || "root".equals(System.getProperty("user.name"));
    }

    /**
     * Fetches and renders the given URL using the warm CDP Chrome instance,
     * falling back to isolated --dump-dom if CDP fails.
     */
    public String fetchRenderedDom(String url, int timeoutSeconds) throws IOException, InterruptedException, TimeoutException {
        if (!chromeAvailable) {
            throw new IllegalStateException("Google Chrome executable not found. Install Google Chrome to scrape Rightmove.");
        }
        try {
            com.glasgow.propertyagent.service.ai.WebSearchClient.assertPublicHttpUri(URI.create(url == null ? "" : url.trim()));
        } catch (IllegalArgumentException bad) {
            throw bad;
        } catch (Exception e) {
            throw new IllegalArgumentException("Refusing to render unsafe or unresolvable URL: " + e.getMessage(), e);
        }

        if (persistentCdpEnabled) {
            try {
                String cdpDom = fetchViaWarmCdp(url, timeoutSeconds);
                if (cdpDom != null && !cdpDom.isBlank()) {
                    return cdpDom;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            } catch (Exception cdpEx) {
                log.warn("Warm CDP fetch fell back to --dump-dom for {}: {}", url, cdpEx.getMessage());
                if (!isWarmChromeResponsive()) {
                    stopWarmChrome();
                }
            }
        }

        return fetchViaDumpDom(url, timeoutSeconds);
    }

    private String fetchViaWarmCdp(String url, int timeoutSeconds) throws Exception {
        long startMs = System.currentTimeMillis();
        int port = ensureWarmChromeRunning();
        cdpRwLock.readLock().lock();
        try {
            if (port != this.warmDebugPort || this.warmChromeProcess == null || !this.warmChromeProcess.isAlive()) {
                throw new IOException("Warm Chrome daemon restarted concurrently");
            }
            HttpClient client = getCdpHttpClient();

            HttpRequest newTabReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/new"))
                .timeout(Duration.ofSeconds(5))
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build();
            HttpResponse<String> newTabRes = client.send(newTabReq, HttpResponse.BodyHandlers.ofString());
            if (newTabRes.statusCode() != 200) {
                throw new IOException("CDP /json/new returned HTTP " + newTabRes.statusCode());
            }

            JsonNode tabNode = objectMapper.readTree(newTabRes.body());
            String targetId = tabNode.path("id").asString("");
            String wsUrl = tabNode.path("webSocketDebuggerUrl").asString("");
            if (targetId.isBlank() || wsUrl.isBlank()) {
                throw new IOException("CDP /json/new missing id or webSocketDebuggerUrl");
            }

            WebSocket ws = null;
            try {
                CompletableFuture<Void> loadFired = new CompletableFuture<>();
                AtomicBoolean navigationDispatched = new AtomicBoolean(false);
                AtomicReference<String> expectedFrameId = new AtomicReference<>();
                Map<Integer, CompletableFuture<JsonNode>> pendingResponses = new ConcurrentHashMap<>();

                WebSocket.Listener listener = new WebSocket.Listener() {
                    private final StringBuilder buffer = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        if (buffer.length() + data.length() > MAX_DUMP_DOM_BYTES) {
                            IOException overflow = new IOException("CDP message exceeded " + MAX_DUMP_DOM_BYTES + " bytes limit");
                            buffer.setLength(0);
                            loadFired.completeExceptionally(overflow);
                            pendingResponses.forEach((k, f) -> f.completeExceptionally(overflow));
                            pendingResponses.clear();
                            webSocket.abort();
                            return null;
                        }
                        buffer.append(data);
                        if (last) {
                            String jsonText = buffer.toString();
                            buffer.setLength(0);
                            try {
                                JsonNode msg = objectMapper.readTree(jsonText);
                                if (msg.has("id")) {
                                    int id = msg.get("id").asInt();
                                    CompletableFuture<JsonNode> fut = pendingResponses.remove(id);
                                    if (fut != null) fut.complete(msg);
                                } else if (navigationDispatched.get()) {
                                    String method = msg.path("method").asString("");
                                    if ("Page.loadEventFired".equals(method)) {
                                        loadFired.complete(null);
                                    } else if ("Page.frameStoppedLoading".equals(method)) {
                                        String targetFrame = expectedFrameId.get();
                                        String evFrame = msg.path("params").path("frameId").asString("");
                                        if (targetFrame == null || targetFrame.isBlank() || targetFrame.equals(evFrame)) {
                                            loadFired.complete(null);
                                        }
                                    }
                                }
                            } catch (Exception parseEx) {
                                log.debug("CDP message parse error: {}", parseEx.getMessage());
                            }
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        loadFired.completeExceptionally(error);
                        pendingResponses.forEach((k, f) -> f.completeExceptionally(error));
                        pendingResponses.clear();
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        IOException closedEx = new IOException("CDP WebSocket closed (" + statusCode + ": " + reason + ")");
                        loadFired.completeExceptionally(closedEx);
                        pendingResponses.forEach((k, f) -> f.completeExceptionally(closedEx));
                        pendingResponses.clear();
                        return null;
                    }
                };

                AtomicBoolean wsAbandoned = new AtomicBoolean(false);
                CompletableFuture<WebSocket> wsFuture = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create(wsUrl), listener)
                    .whenComplete((socket, err) -> {
                        if (wsAbandoned.get() && socket != null) {
                            socket.abort();
                        }
                    });
                try {
                    ws = wsFuture.get(5, TimeUnit.SECONDS);
                } catch (Exception connectEx) {
                    wsAbandoned.set(true);
                    wsFuture.cancel(true);
                    throw connectEx;
                }

                sendCdpCommand(ws, pendingResponses, 1, "Page.enable", Map.of(), 5);
                navigationDispatched.set(true);
                JsonNode navRes = sendCdpCommand(ws, pendingResponses, 2, "Page.navigate", Map.of("url", url), Math.max(5, timeoutSeconds));
                String navErr = navRes.path("result").path("errorText").asString("");
                if (!navErr.isBlank()) {
                    throw new IOException("Chrome Page.navigate error for " + url + ": " + navErr);
                }
                String navFrameId = navRes.path("result").path("frameId").asString("");
                if (!navFrameId.isBlank()) {
                    expectedFrameId.set(navFrameId);
                }

                try {
                    loadFired.get(Math.max(4, timeoutSeconds - 2), TimeUnit.SECONDS);
                } catch (TimeoutException te) {
                    log.debug("CDP load event timeout after {}s for {} — reading hydrated DOM", timeoutSeconds, url);
                }
                Thread.sleep(200);

                JsonNode evalRes = sendCdpCommand(
                    ws,
                    pendingResponses,
                    3,
                    "Runtime.evaluate",
                    Map.of("expression", "document.documentElement.outerHTML", "returnByValue", true),
                    10
                );
                String dom = evalRes.path("result").path("result").path("value").asString("");
                long elapsedMs = System.currentTimeMillis() - startMs;
                log.debug("Warm CDP Chrome fetched {} ({} chars) in {} ms", url, dom.length(), elapsedMs);
                return dom;
            } finally {
                boolean wasInterrupted = Thread.interrupted();
                try {
                    if (ws != null) {
                        final WebSocket wsRef = ws;
                        try {
                            wsRef.sendClose(WebSocket.NORMAL_CLOSURE, "done")
                                .orTimeout(2, TimeUnit.SECONDS)
                                .exceptionally(ex -> {
                                    wsRef.abort();
                                    return null;
                                })
                                .join();
                        } catch (Exception e) {
                            try { wsRef.abort(); } catch (Exception ignored) {}
                            log.debug("CDP WebSocket close note: {}", e.getMessage());
                        }
                    }
                    try {
                        HttpRequest closeReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/close/" + targetId))
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build();
                        client.send(closeReq, HttpResponse.BodyHandlers.discarding());
                    } catch (Exception e) {
                        log.debug("CDP tab close note: {}", e.getMessage());
                    }
                } finally {
                    if (wasInterrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } finally {
            cdpRwLock.readLock().unlock();
            rescheduleIdleShutdown();
            int served = cdpPagesServed.incrementAndGet();
            if (served >= MAX_CDP_PAGES_BEFORE_RECYCLE && cdpPagesServed.compareAndSet(served, 0)) {
                log.info("Recycling warm Headless Chrome CDP daemon after {} served pages.", MAX_CDP_PAGES_BEFORE_RECYCLE);
                stopWarmChrome();
            }
        }
    }

    private JsonNode sendCdpCommand(
            WebSocket ws,
            Map<Integer, CompletableFuture<JsonNode>> pendingResponses,
            int id,
            String method,
            Map<String, Object> params,
            int timeoutSec) throws Exception {
        CompletableFuture<JsonNode> fut = new CompletableFuture<>();
        pendingResponses.put(id, fut);
        String payload = objectMapper.writeValueAsString(Map.of(
            "id", id,
            "method", method,
            "params", params
        ));
        ws.sendText(payload, true).get(5, TimeUnit.SECONDS);
        JsonNode res = fut.get(timeoutSec, TimeUnit.SECONDS);
        if (res != null && res.has("error") && !res.path("error").isNull()) {
            throw new IOException("CDP " + method + " failed: " + res.path("error"));
        }
        return res;
    }

    private void rescheduleIdleShutdown() {
        if (idleShutdownExecutor.isShutdown()) {
            return;
        }
        try {
            ScheduledFuture<?> next = idleShutdownExecutor.schedule(() -> {
                log.debug("Shutting down idle warm Headless Chrome CDP daemon after {}m inactivity.", IDLE_SHUTDOWN_MINUTES);
                stopWarmChrome();
            }, IDLE_SHUTDOWN_MINUTES, TimeUnit.MINUTES);
            ScheduledFuture<?> prev = idleShutdownTask.getAndSet(next);
            if (prev != null) {
                prev.cancel(false);
            }
        } catch (Exception e) {
            log.debug("Idle Chrome reaper schedule skipped: {}", e.getMessage());
        }
    }

    private int ensureWarmChromeRunning() throws Exception {
        Process proc = this.warmChromeProcess;
        if (proc != null && proc.isAlive() && this.warmDebugPort > 0) {
            return this.warmDebugPort;
        }
        cdpRwLock.writeLock().lock();
        try {
            if (this.warmChromeProcess != null && this.warmChromeProcess.isAlive() && this.warmDebugPort > 0) {
                return this.warmDebugPort;
            }
            stopWarmChromeLocked();

            int freePort;
            try (ServerSocket ss = new ServerSocket(0)) {
                freePort = ss.getLocalPort();
            }
            Path profileDir = Files.createTempDirectory("glasgow-prop-chrome-cdp-");
            List<String> cmd = buildWarmChromeLaunchCommand(freePort, profileDir);

            Process started = new ProcessBuilder(cmd).start();
            drainStreamAsync(started.getInputStream());
            drainStreamAsync(started.getErrorStream());

            HttpClient client = getCdpHttpClient();
            URI versionUri = URI.create("http://127.0.0.1:" + freePort + "/json/version");
            boolean ready = false;
            try {
                for (int attempt = 0; attempt < 24; attempt++) {
                    if (!started.isAlive()) {
                        break;
                    }
                    try {
                        HttpRequest req = HttpRequest.newBuilder(versionUri).timeout(Duration.ofMillis(400)).GET().build();
                        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (res.statusCode() == 200) {
                            ready = true;
                            break;
                        }
                        Thread.sleep(250);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ie;
                    } catch (Exception e) {
                        Thread.sleep(250);
                    }
                }
            } catch (InterruptedException ie) {
                killProcessAndWait(started);
                deleteDirectoryQuietly(profileDir);
                Thread.currentThread().interrupt();
                throw ie;
            }

            if (!ready) {
                killProcessAndWait(started);
                deleteDirectoryQuietly(profileDir);
                throw new IOException("Timed out waiting for warm Chrome CDP port " + freePort);
            }

            this.warmChromeProcess = started;
            this.warmDebugPort = freePort;
            this.warmProfileDir = profileDir;
            this.cdpPagesServed.set(0);
            rescheduleIdleShutdown();
            log.info("Started warm persistent Headless Chrome CDP daemon on 127.0.0.1:{}", freePort);
            return freePort;
        } finally {
            cdpRwLock.writeLock().unlock();
        }
    }

    private boolean isWarmChromeResponsive() {
        Process proc = this.warmChromeProcess;
        int port = this.warmDebugPort;
        if (proc == null || !proc.isAlive() || port <= 0) {
            return false;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                .timeout(Duration.ofSeconds(1))
                .GET()
                .build();
            HttpResponse<String> res = getCdpHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private void stopWarmChrome() {
        cdpRwLock.writeLock().lock();
        try {
            stopWarmChromeLocked();
        } finally {
            cdpRwLock.writeLock().unlock();
        }
    }

    private void stopWarmChromeLocked() {
        Process proc = this.warmChromeProcess;
        this.warmChromeProcess = null;
        this.warmDebugPort = -1;
        this.cdpPagesServed.set(0);
        if (proc != null) {
            killProcessAndWait(proc);
        }
        Path dir = this.warmProfileDir;
        this.warmProfileDir = null;
        if (dir != null) {
            deleteDirectoryQuietly(dir);
        }
    }

    private HttpClient getCdpHttpClient() {
        HttpClient client = this.cdpHttpClient;
        if (client == null) {
            synchronized (this) {
                client = this.cdpHttpClient;
                if (client == null) {
                    client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
                    this.cdpHttpClient = client;
                }
            }
        }
        return client;
    }

    private void drainStreamAsync(InputStream stream) {
        Thread.ofVirtual().start(() -> {
            try (InputStream in = stream) {
                in.transferTo(OutputStream.nullOutputStream());
            } catch (IOException e) {
                log.debug("Chrome stream drain ended: {}", e.getMessage());
            }
        });
    }

    private void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                boolean[] locked = {false};
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (AccessDeniedException ade) {
                            locked[0] = true;
                            log.debug("Temp Chrome file briefly locked {}: {}", p, ade.getMessage());
                        } catch (IOException e) {
                            log.debug("Failed deleting temp Chrome file {}: {}", p, e.getMessage());
                        }
                    });
                } catch (Exception e) {
                    log.debug("Failed walking temp Chrome profile dir {}: {}", dir, e.getMessage());
                }
                if (!Files.exists(dir) || !locked[0]) {
                    return;
                }
                try {
                    Thread.sleep(150L * (attempt + 1));
                } catch (InterruptedException ie) {
                    wasInterrupted = true;
                    break;
                }
            }
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private String fetchViaDumpDom(String url, int timeoutSeconds) throws IOException, InterruptedException, TimeoutException {
        Path dumpProfileDir = Files.createTempDirectory("glasgow-prop-dump-dom-");
        Process process = null;
        try {
            List<String> command = new ArrayList<>();
            command.add(resolvedChromePath);
            command.add("--headless=new");
            command.add("--user-data-dir=" + dumpProfileDir.toAbsolutePath());
            if (chromeUserAgentOverride != null && !chromeUserAgentOverride.isBlank()) {
                command.add("--user-agent=" + chromeUserAgentOverride.trim());
            }
            command.add("--blink-settings=imagesEnabled=false");
            command.add("--disable-gpu");
            if (shouldUseNoSandbox()) {
                command.add("--no-sandbox");
                command.add("--disable-dev-shm-usage");
            }
            command.add("--disable-extensions");
            command.add("--disable-background-networking");
            command.add("--no-first-run");
            command.add("--mute-audio");
            command.add("--disk-cache-size=1");
            command.add("--media-cache-size=1");
            command.add("--disable-crash-reporter");
            command.add("--window-size=1920,1080");
            command.add("--dump-dom");
            command.add("--");
            command.add(url);

            long startMs = System.currentTimeMillis();
            process = new ProcessBuilder(command).start();
            final Process procRef = process;

            ByteArrayOutputStream stdout = new ByteArrayOutputStream(65_536);
            Thread outThread = Thread.ofVirtual().start(() -> {
                byte[] buf = new byte[8192];
                try (InputStream is = procRef.getInputStream()) {
                    int total = 0;
                    int r;
                    while ((r = is.read(buf)) != -1) {
                        int remaining = MAX_DUMP_DOM_BYTES - total;
                        if (remaining > 0) {
                            int writeLen = Math.min(r, remaining);
                            synchronized (stdout) {
                                stdout.write(buf, 0, writeLen);
                            }
                            total += writeLen;
                        }
                    }
                } catch (IOException e) {
                    log.debug("Chrome --dump-dom stdout closed: {}", e.getMessage());
                }
            });

            Thread errThread = Thread.ofVirtual().start(() -> {
                try (InputStream es = procRef.getErrorStream()) {
                    es.transferTo(OutputStream.nullOutputStream());
                } catch (IOException e) {
                    log.debug("Chrome --dump-dom stderr closed: {}", e.getMessage());
                }
            });

            boolean finished;
            try {
                finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                killProcessAndWait(process);
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (!finished) {
                killProcessAndWait(process);
                throw new TimeoutException("Headless Chrome timed out after " + timeoutSeconds + "s fetching " + url);
            }

            try {
                outThread.join(2000);
                errThread.join(1000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            int exitCode = process.exitValue();
            String dom;
            synchronized (stdout) {
                dom = stdout.toString(StandardCharsets.UTF_8);
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.debug("Headless Chrome (--dump-dom) fetched {} ({} chars, exitCode={}) in {} ms", url, dom.length(), exitCode, elapsedMs);

            return dom;
        } finally {
            if (process != null && process.isAlive()) {
                killProcessAndWait(process);
            }
            deleteDirectoryQuietly(dumpProfileDir);
        }
    }

    private void killProcessAndWait(Process process) {
        if (process == null) return;
        List<ProcessHandle> descendants = List.of();
        try {
            descendants = process.descendants().toList();
            for (ProcessHandle ph : descendants) {
                try {
                    ph.destroyForcibly();
                } catch (Exception e) {
                    log.debug("Failed destroying Chrome child process: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("Error listing Chrome process descendants: {}", e.getMessage());
        }
        try {
            process.destroyForcibly();
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("Error waiting for Chrome process termination: {}", e.getMessage());
        }
        for (ProcessHandle ph : descendants) {
            try {
                ph.onExit().orTimeout(2, TimeUnit.SECONDS).join();
            } catch (Exception ignored) {
            }
        }
    }

    private String detectChromeExecutable() {
        if (configuredChromePath != null && !configuredChromePath.isBlank()) {
            Path p = Path.of(configuredChromePath);
            if (Files.isExecutable(p)) return p.toAbsolutePath().toString();
        }

        String envChrome = System.getenv("CHROME_PATH");
        if (envChrome != null && !envChrome.isBlank()) {
            Path p = Path.of(envChrome);
            if (Files.isExecutable(p)) return p.toAbsolutePath().toString();
        }

        List<String> candidates = List.of(
            "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
            System.getenv("LOCALAPPDATA") != null ? System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe" : "",
            "/usr/bin/google-chrome",
            "/usr/bin/google-chrome-stable",
            "/usr/bin/chromium",
            "/usr/bin/chromium-browser",
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
        );

        for (String c : candidates) {
            if (c.isBlank()) continue;
            try {
                Path p = Path.of(c);
                if (Files.exists(p) && Files.isExecutable(p)) {
                    return p.toAbsolutePath().toString();
                }
            } catch (Exception e) {
                log.debug("Chrome candidate probe skipped ({}): {}", c, e.getMessage());
            }
        }

        return null;
    }
}
