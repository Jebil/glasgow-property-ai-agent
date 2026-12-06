package com.glasgow.propertyagent.service.ai;

import com.glasgow.propertyagent.service.scraping.RightmoveScraperService;
import com.glasgow.propertyagent.service.scraping.ScrapeJobCoordinator;
import com.glasgow.propertyagent.service.app.ReadOnlySqlExecutor;
import com.glasgow.propertyagent.service.app.BuyerWorkflowService;
import com.glasgow.propertyagent.service.app.StationCommuteService;

import com.glasgow.propertyagent.model.BuyerWorkflowState;
import com.glasgow.propertyagent.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/**
 * AI chat assistant for custom property search, dynamic database querying,
 * system log checking, buyer workflow automation, and background scrape control.
 */
@Service
public class ChatAssistantService {

    private static final Logger log = LoggerFactory.getLogger(ChatAssistantService.class);

    static final int MAX_TOOL_ROUNDS = 5;
    static final int MAX_HISTORY_MESSAGES = 12;
    static final Set<String> VALID_PROPERTY_TYPES = Set.of("Detached", "Semi-Detached", "Terraced", "Bungalow", "Flat");
    static final Set<String> VALID_TRANSPORT_MODES = Set.of("Train", "Subway", "Bus");
    static final Set<String> VALID_PRIORITIES = Set.of("MUST_HAVE", "HIGH", "MEDIUM", "NICE_TO_HAVE");
    static final Set<String> VALID_VIEWING_STATUSES = Set.of("NONE", "BOOKED", "VISITED", "OFFER_PLACED");

    public record ChatMessage(String role, String content) {}

    public record ChatRequest(
        List<ChatMessage> messages,
        Map<String, Object> filters,
        List<Map<String, Object>> topResults
    ) {}

    public record ChatResponse(
        String reply,
        List<Map<String, Object>> actions,
        List<String> toolTrace,
        String thinking,
        String model
    ) {
        public ChatResponse(String reply, List<Map<String, Object>> actions, List<String> toolTrace, String model) {
            this(reply, actions, toolTrace, "", model);
        }
    }

    private final OllamaApiClient ollama;
    private final ObjectMapper objectMapper;
    private final JdbcClient jdbcClient;
    private final PropertyEmbeddingService embeddingService;
    private final ReadOnlySqlExecutor sqlExecutor;
    private final WebSearchClient webClient;
    private final RightmoveScraperService scraperService;
    private final BuyerWorkflowService buyerWorkflowService;
    private final StationCommuteService stationCommuteService;
    private final String chatModel;
    private final int chatNumCtx;
    private volatile Path logFilePath = Path.of("logs", "property-agent.log");
    private final ThreadLocal<CurrentUser> activeChatUser = new ThreadLocal<>();
    private volatile ScrapeJobCoordinator scrapeJobCoordinator;

    @Autowired(required = false)
    public void setScrapeJobCoordinator(ScrapeJobCoordinator scrapeJobCoordinator) {
        this.scrapeJobCoordinator = scrapeJobCoordinator;
    }

    public ChatAssistantService(
            OllamaApiClient ollama,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            PropertyEmbeddingService embeddingService,
            ReadOnlySqlExecutor sqlExecutor,
            WebSearchClient webClient,
            String chatModel) {
        this(ollama, objectMapper, jdbcTemplate, embeddingService, sqlExecutor, webClient, null, null, null, chatModel, 8192);
    }

    public ChatAssistantService(
            OllamaApiClient ollama,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            PropertyEmbeddingService embeddingService,
            ReadOnlySqlExecutor sqlExecutor,
            WebSearchClient webClient,
            RightmoveScraperService scraperService,
            BuyerWorkflowService buyerWorkflowService,
            String chatModel) {
        this(ollama, objectMapper, jdbcTemplate, embeddingService, sqlExecutor, webClient,
            scraperService, buyerWorkflowService, null, chatModel, 8192);
    }

    @Autowired
    public ChatAssistantService(
            OllamaApiClient ollama,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            PropertyEmbeddingService embeddingService,
            ReadOnlySqlExecutor sqlExecutor,
            WebSearchClient webClient,
            @Autowired(required = false) RightmoveScraperService scraperService,
            @Autowired(required = false) BuyerWorkflowService buyerWorkflowService,
            @Autowired(required = false) StationCommuteService stationCommuteService,
            @Value("${AI_CHAT_MODEL:${property-agent.ollama.chat-model:${AI_RANKING_MODEL:${property-agent.ollama.ranking-model:gemma4:e2b}}}}") String chatModel,
            @Value("${property-agent.ollama.chat-num-ctx:8192}") int chatNumCtx) {
        this.ollama = ollama;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.jdbcClient = jdbcTemplate != null ? JdbcClient.create(jdbcTemplate) : null;
        this.embeddingService = embeddingService;
        this.sqlExecutor = sqlExecutor;
        this.webClient = webClient;
        this.scraperService = scraperService;
        this.buyerWorkflowService = buyerWorkflowService;
        this.stationCommuteService = stationCommuteService;
        this.chatModel = chatModel;
        this.chatNumCtx = Math.max(4096, Math.min(32768, chatNumCtx));
    }

    @FunctionalInterface
    public interface ChatStreamListener {
        void onEvent(String eventType, Object payload);
    }

    // ------------------------------------------------------------------ chat loop

    public ChatResponse chat(ChatRequest request) {
        CurrentUser threadUser = activeChatUser.get();
        return chatInternal(
            request,
            threadUser != null ? threadUser : CurrentUser.localAdmin(),
            (eventType, payload) -> {},
            () -> false,
            false
        );
    }

    public ChatResponse chat(ChatRequest request, CurrentUser currentUser) {
        if (currentUser == null || currentUser.isAdmin()) {
            activeChatUser.set(currentUser != null ? currentUser : CurrentUser.localAdmin());
            try {
                return chat(request);
            } finally {
                activeChatUser.remove();
            }
        }
        return chatInternal(request, currentUser, (eventType, payload) -> {}, () -> false, false);
    }

    public ChatResponse chat(ChatRequest request, ChatStreamListener streamListener) {
        CurrentUser threadUser = activeChatUser.get();
        return chatInternal(
            request,
            threadUser != null ? threadUser : CurrentUser.localAdmin(),
            streamListener,
            () -> false,
            streamListener != null
        );
    }

    public ChatResponse chat(ChatRequest request, ChatStreamListener streamListener, BooleanSupplier isCancelled) {
        CurrentUser threadUser = activeChatUser.get();
        return chatInternal(
            request,
            threadUser != null ? threadUser : CurrentUser.localAdmin(),
            streamListener,
            isCancelled,
            streamListener != null
        );
    }

    public ChatResponse chat(
            ChatRequest request,
            CurrentUser currentUser,
            ChatStreamListener streamListener,
            BooleanSupplier isCancelled) {
        if (currentUser == null || currentUser.isAdmin()) {
            activeChatUser.set(currentUser != null ? currentUser : CurrentUser.localAdmin());
            try {
                return chat(request, streamListener, isCancelled);
            } finally {
                activeChatUser.remove();
            }
        }
        return chatInternal(request, currentUser, streamListener, isCancelled, streamListener != null);
    }

    private ChatResponse chatInternal(
            ChatRequest request,
            CurrentUser currentUser,
            ChatStreamListener streamListener,
            BooleanSupplier isCancelled,
            boolean allowStreaming) {
        CurrentUser effectiveUser = currentUser != null ? currentUser : CurrentUser.localAdmin();
        boolean isAdmin = effectiveUser.isAdmin();
        ChatStreamListener listener = streamListener != null ? streamListener : (t, p) -> {};
        BooleanSupplier cancelledCheck = isCancelled != null ? isCancelled : () -> false;
        boolean streamTokens = allowStreaming && ollama != null && ollama.isStreamingSupported();
        List<Map<String, Object>> actions = new ArrayList<>();
        List<String> trace = new ArrayList<>();

        List<Map<String, Object>> historyMsgs = new ArrayList<>();
        List<ChatMessage> history = request == null || request.messages() == null ? List.of() : request.messages();
        int from = Math.max(0, history.size() - MAX_HISTORY_MESSAGES);
        for (ChatMessage m : history.subList(from, history.size())) {
            if (m == null || m.content() == null || m.content().isBlank()) continue;
            String role = "assistant".equalsIgnoreCase(m.role()) ? "assistant" : "user";
            historyMsgs.add(Map.of("role", role, "content", truncate(m.content(), 4000)));
        }
        // Drop orphaned leading assistant messages after slicing history so conversation opens cleanly on "user"
        while (!historyMsgs.isEmpty() && "assistant".equals(historyMsgs.get(0).get("role"))) {
            historyMsgs.remove(0);
        }

        List<Map<String, Object>> convo = new ArrayList<>(historyMsgs.size() + 1);
        convo.add(Map.of("role", "system", "content", buildSystemPrompt(request)));
        convo.addAll(historyMsgs);

        if (convo.size() == 1) {
            ChatResponse emptyResp = new ChatResponse(
                "Ask me anything about the properties, your current filters, buying in Scotland, or managing scrapes & logs.",
                actions, trace, chatModel
            );
            listener.onEvent("done", emptyResp);
            return emptyResp;
        }

        String latestUserMessage = "";
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessage m = history.get(i);
            if (m != null && !"assistant".equalsIgnoreCase(m.role()) && m.content() != null && !m.content().isBlank()) {
                latestUserMessage = m.content().trim();
                break;
            }
        }
        long chatStartMs = System.currentTimeMillis();
        int topCount = (request == null || request.topResults() == null) ? 0 : request.topResults().size();
        log.info("Chat start: model='{}', numCtx={}, historyMsgs={}, topResults={}, prompt='{}'",
            chatModel, chatNumCtx, convo.size() - 1, topCount, truncate(latestUserMessage.replaceAll("\\s+", " "), 200));

        boolean useTools = true;
        String notice = "";
        StringBuilder accumulatedThinking = new StringBuilder();
        try {
            for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                if (cancelledCheck.getAsBoolean()) {
                    log.info("Chat stream cancelled by client before round {}", round + 1);
                    return new ChatResponse("Request cancelled.", actions, trace, accumulatedThinking.toString(), chatModel);
                }
                boolean allowToolsThisRound = useTools && round < MAX_TOOL_ROUNDS - 1;
                listener.onEvent("status", Map.of(
                    "round", round + 1,
                    "message", round == 0 ? "AI is analyzing your request..." : "AI is synthesizing tool results (step " + (round + 1) + ")..."
                ));
                long roundStartMs = System.currentTimeMillis();
                final boolean[] thinkingStreamedThisRound = new boolean[]{false};
                pruneConversationToBudget(convo, chatNumCtx);
                JsonNode resp;
                try {
                    resp = invokeChatRound(
                        convo, allowToolsThisRound, isAdmin, streamTokens, cancelledCheck,
                        listener, accumulatedThinking, thinkingStreamedThisRound, notice
                    );
                } catch (Exception e) {
                    if (allowToolsThisRound && looksLikeToolsUnsupported(e)) {
                        log.warn("Model '{}' rejected tools; continuing as plain chat: {}", chatModel, e.getMessage());
                        useTools = false;
                        allowToolsThisRound = false;
                        notice = "(This model build does not support tool calling, so I can't run app tools right now.)\n\n";
                        if (streamTokens) {
                            listener.onEvent("token", Map.of("delta", notice, "text", notice));
                        }
                        thinkingStreamedThisRound[0] = false;
                        resp = invokeChatRound(
                            convo, false, isAdmin, streamTokens, cancelledCheck,
                            listener, accumulatedThinking, thinkingStreamedThisRound, notice
                        );
                    } else {
                        throw e;
                    }
                }
                long roundMs = System.currentTimeMillis() - roundStartMs;
                if (cancelledCheck.getAsBoolean()) {
                    log.info("Chat stream cancelled by client during round {}", round + 1);
                    return new ChatResponse("Request cancelled.", actions, trace, accumulatedThinking.toString(), chatModel);
                }
                int promptTokens = resp.path("prompt_eval_count").asInt(-1);
                int evalTokens = resp.path("eval_count").asInt(-1);
                String doneReason = resp.path("done_reason").asString("");

                JsonNode msg = resp.path("message");
                String rawThinking = msg.path("thinking").isString() ? msg.path("thinking").asString("")
                    : msg.path("reasoning_content").isString() ? msg.path("reasoning_content").asString("") : "";
                if (!thinkingStreamedThisRound[0] && !rawThinking.isBlank()) {
                    if (accumulatedThinking.length() > 0) accumulatedThinking.append("\n");
                    accumulatedThinking.append(rawThinking.trim());
                    listener.onEvent("thinking", Map.of("thinking", accumulatedThinking.toString()));
                }
                JsonNode toolCalls = msg.path("tool_calls");
                int toolCount = toolCalls.isArray() ? toolCalls.size() : 0;
                log.info("Chat round {}/{} ({}ms): model='{}', promptTokens={}, evalTokens={}, numCtx={}, doneReason='{}', toolCalls={}",
                    round + 1, MAX_TOOL_ROUNDS, roundMs, chatModel, promptTokens, evalTokens, chatNumCtx, doneReason, toolCount);
                if ((promptTokens > 0 && promptTokens >= (int) (chatNumCtx * 0.90)) || "length".equalsIgnoreCase(doneReason)) {
                    log.warn("Chat context near/at limit (promptTokens={} / numCtx={}, doneReason='{}') — Ollama may truncate earlier prompt/tool context!",
                        promptTokens, chatNumCtx, doneReason);
                }

                if (!allowToolsThisRound || !toolCalls.isArray() || toolCalls.size() == 0) {
                    String reply = msg.path("content").asString("").trim();
                    String thinking = accumulatedThinking.toString();
                    if (thinking.isBlank() && reply.contains("<think>") && reply.contains("</think>")) {
                        int start = reply.indexOf("<think>");
                        int end = reply.indexOf("</think>");
                        if (end > start) {
                            thinking = reply.substring(start + 7, end).trim();
                        }
                    }
                    reply = OllamaPromptTemplates.stripThinkTags(reply);
                    if (reply.isEmpty()) {
                        log.warn("Chat produced empty content after {} round(s) (tools={})", round + 1, trace);
                        reply = "I couldn't produce an answer — please try rephrasing.";
                    }
                    log.info("Chat finished in {}ms ({} round(s), {} tool call(s), {} action(s), replyChars={})",
                        System.currentTimeMillis() - chatStartMs, round + 1, trace.size(), actions.size(), reply.length());
                    ChatResponse finalResp = new ChatResponse(notice + reply, actions, trace, thinking, chatModel);
                    listener.onEvent("done", finalResp);
                    return finalResp;
                }

                @SuppressWarnings("unchecked")
                Map<String, Object> assistantMsg = objectMapper.convertValue(msg, Map.class);
                convo.add(assistantMsg);

                for (JsonNode call : toolCalls) {
                    if (cancelledCheck.getAsBoolean()) {
                        log.info("Chat stream cancelled by client during tool execution loop");
                        return new ChatResponse("Request cancelled.", actions, trace, accumulatedThinking.toString(), chatModel);
                    }
                    String name = call.path("function").path("name").asString("");
                    Map<String, Object> args = parseToolArguments(call.path("function").path("arguments"));
                    String callId = call.path("id").asString("").trim();
                    String traceEntry = name + " " + safeJson(args);
                    trace.add(traceEntry);
                    listener.onEvent("tool", Map.of("name", name, "trace", traceEntry, "tool", traceEntry));
                    List<Map<String, Object>> top = (request == null || request.topResults() == null) ? List.of() : request.topResults();
                    long toolStartMs = System.currentTimeMillis();
                    String result = executeTool(name, args, actions, top, latestUserMessage, effectiveUser);
                    long toolMs = System.currentTimeMillis() - toolStartMs;
                    log.info("Chat tool '{}' completed in {}ms (args={}, resultChars={})",
                        name, toolMs, truncate(safeJson(args), 220), result.length());
                    if (result.contains("\"error\":")) {
                        log.warn("Chat tool '{}' returned error payload: {}", name, truncate(result, 300));
                    }
                    Map<String, Object> toolMsg = new LinkedHashMap<>();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_name", name);
                    if (!callId.isBlank()) {
                        toolMsg.put("tool_call_id", callId);
                    }
                    toolMsg.put("content", result);
                    convo.add(toolMsg);
                }
            }
            log.warn("Chat hit MAX_TOOL_ROUNDS ({}) in {}ms without final answer; trace={}",
                MAX_TOOL_ROUNDS, System.currentTimeMillis() - chatStartMs, trace);
            ChatResponse maxRoundResp = new ChatResponse(
                notice + "I used several tools but couldn't finish — please narrow the question.",
                actions, trace, accumulatedThinking.toString(), chatModel
            );
            listener.onEvent("done", maxRoundResp);
            return maxRoundResp;
        } catch (Exception e) {
            log.warn("Chat assistant failed after {}ms: {}", System.currentTimeMillis() - chatStartMs, e.getMessage(), e);
            ChatResponse errResp = new ChatResponse("The local AI model is unavailable right now (" + e.getMessage()
                + "). Check that Ollama is running.", actions, trace, accumulatedThinking.toString(), chatModel);
            listener.onEvent("done", errResp);
            return errResp;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseToolArguments(JsonNode argsNode) {
        return ChatToolSchemaRegistry.parseToolArguments(objectMapper, argsNode);
    }

    private JsonNode invokeChatRound(
            List<Map<String, Object>> convo,
            boolean withTools,
            boolean isAdmin,
            boolean streamTokens,
            BooleanSupplier cancelledCheck,
            ChatStreamListener listener,
            StringBuilder accumulatedThinking,
            boolean[] thinkingStreamedOut,
            String prefixNotice) {
        if (!streamTokens) {
            return ollama.postChatJson(buildOllamaBody(convo, withTools, false, isAdmin));
        }
        StringBuilder visibleReply = new StringBuilder(prefixNotice != null ? prefixNotice : "");
        StringBuilder tagBuf = new StringBuilder();
        boolean[] inThink = new boolean[]{false};

        OllamaApiClient.StreamTokenConsumer consumer = (contentDelta, thinkingDelta) -> {
            if (thinkingDelta != null && !thinkingDelta.isEmpty()) {
                if (!thinkingStreamedOut[0] && accumulatedThinking.length() > 0) {
                    accumulatedThinking.append("\n");
                }
                thinkingStreamedOut[0] = true;
                accumulatedThinking.append(thinkingDelta);
                listener.onEvent("thinking", Map.of("thinking", accumulatedThinking.toString()));
            }
            if (contentDelta != null && !contentDelta.isEmpty()) {
                tagBuf.append(contentDelta);
                flushStreamTagBuffer(tagBuf, inThink, visibleReply, accumulatedThinking, thinkingStreamedOut, listener, false);
            }
        };

        JsonNode resp = ollama.postChatStream(buildOllamaBody(convo, withTools, true, isAdmin), consumer, cancelledCheck);
        if (tagBuf.length() > 0) {
            flushStreamTagBuffer(tagBuf, inThink, visibleReply, accumulatedThinking, thinkingStreamedOut, listener, true);
        }
        return resp;
    }

    private static void flushStreamTagBuffer(
            StringBuilder buf,
            boolean[] inThink,
            StringBuilder visibleReply,
            StringBuilder accumulatedThinking,
            boolean[] thinkingStreamedOut,
            ChatStreamListener listener,
            boolean endOfRound) {
        while (buf.length() > 0) {
            if (!inThink[0]) {
                int openIdx = buf.indexOf("<think>");
                if (openIdx >= 0) {
                    if (openIdx > 0) {
                        String delta = buf.substring(0, openIdx);
                        visibleReply.append(delta);
                        listener.onEvent("token", Map.of("delta", delta, "text", visibleReply.toString()));
                    }
                    buf.delete(0, openIdx + 7);
                    inThink[0] = true;
                    continue;
                }
                int holdIdx = endOfRound ? -1 : partialTagSuffixIndex(buf, "<think>");
                int flushLen = holdIdx >= 0 ? holdIdx : buf.length();
                if (flushLen > 0) {
                    String delta = buf.substring(0, flushLen);
                    buf.delete(0, flushLen);
                    visibleReply.append(delta);
                    listener.onEvent("token", Map.of("delta", delta, "text", visibleReply.toString()));
                }
                break;
            } else {
                int closeIdx = buf.indexOf("</think>");
                if (closeIdx >= 0) {
                    if (closeIdx > 0) {
                        appendThinkingStreamDelta(accumulatedThinking, buf.substring(0, closeIdx), thinkingStreamedOut, listener);
                    }
                    buf.delete(0, closeIdx + 8);
                    inThink[0] = false;
                    continue;
                }
                int holdIdx = endOfRound ? -1 : partialTagSuffixIndex(buf, "</think>");
                int flushLen = holdIdx >= 0 ? holdIdx : buf.length();
                if (flushLen > 0) {
                    appendThinkingStreamDelta(accumulatedThinking, buf.substring(0, flushLen), thinkingStreamedOut, listener);
                    buf.delete(0, flushLen);
                }
                break;
            }
        }
    }

    private static void appendThinkingStreamDelta(
            StringBuilder accumulatedThinking,
            String delta,
            boolean[] thinkingStreamedOut,
            ChatStreamListener listener) {
        if (delta.isEmpty()) return;
        if (!thinkingStreamedOut[0] && accumulatedThinking.length() > 0) {
            accumulatedThinking.append("\n");
        }
        thinkingStreamedOut[0] = true;
        accumulatedThinking.append(delta);
        listener.onEvent("thinking", Map.of("thinking", accumulatedThinking.toString()));
    }

    private static int partialTagSuffixIndex(StringBuilder buf, String tag) {
        int maxCheck = Math.min(buf.length(), tag.length() - 1);
        for (int len = maxCheck; len >= 1; len--) {
            int start = buf.length() - len;
            boolean match = true;
            for (int i = 0; i < len; i++) {
                if (buf.charAt(start + i) != tag.charAt(i)) {
                    match = false;
                    break;
                }
            }
            if (match) return start;
        }
        return -1;
    }

    public static int pruneConversationToBudget(List<Map<String, Object>> convo, int numCtx) {
        if (convo == null || convo.size() <= 2) {
            return convo == null ? 0 : totalConvoChars(convo);
        }
        int maxPromptChars = Math.max(8_000, (numCtx - 3_800) * 3);
        int totalChars = totalConvoChars(convo);
        if (totalChars <= maxPromptChars) {
            return totalChars;
        }

        int latestUserIdx = -1;
        for (int i = convo.size() - 1; i >= 1; i--) {
            if ("user".equalsIgnoreCase(String.valueOf(convo.get(i).get("role")))) {
                latestUserIdx = i;
                break;
            }
        }
        int protectedStart = latestUserIdx > 0 ? latestUserIdx : Math.max(1, convo.size() - 2);

        // Phase 1: Drop oldest complete turn units (user + following assistant/tool messages) before the active user turn
        while (totalChars > maxPromptChars && protectedStart > 1) {
            Map<String, Object> removed = convo.remove(1);
            protectedStart--;
            totalChars -= msgCharLen(removed);
            while (protectedStart > 1 && !"user".equalsIgnoreCase(String.valueOf(convo.get(1).get("role")))) {
                Map<String, Object> follow = convo.remove(1);
                protectedStart--;
                totalChars -= msgCharLen(follow);
            }
        }

        // Phase 2: Trim bulky earlier tool responses in the active round if still over budget
        if (totalChars > maxPromptChars) {
            for (int i = protectedStart + 1; i < convo.size() - 1 && totalChars > maxPromptChars; i++) {
                Map<String, Object> msg = convo.get(i);
                if ("tool".equalsIgnoreCase(String.valueOf(msg.get("role")))) {
                    String content = String.valueOf(msg.getOrDefault("content", ""));
                    if (content.length() > 1200) {
                        String shortened = truncate(content, 1200);
                        totalChars -= (content.length() - shortened.length());
                        Map<String, Object> updated = new LinkedHashMap<>(msg);
                        updated.put("content", shortened);
                        convo.set(i, updated);
                    }
                }
            }
        }
        return totalChars;
    }

    private static int totalConvoChars(List<Map<String, Object>> convo) {
        int sum = 0;
        for (Map<String, Object> m : convo) {
            sum += msgCharLen(m);
        }
        return sum;
    }

    private static int msgCharLen(Map<String, Object> m) {
        if (m == null) return 0;
        Object c = m.get("content");
        int len = c == null ? 0 : String.valueOf(c).length();
        Object tc = m.get("tool_calls");
        if (tc != null) len += String.valueOf(tc).length();
        return len + 24;
    }

    private Map<String, Object> buildOllamaBody(List<Map<String, Object>> convo, boolean withTools) {
        return buildOllamaBody(convo, withTools, false, true);
    }

    private Map<String, Object> buildOllamaBody(List<Map<String, Object>> convo, boolean withTools, boolean stream, boolean includeAdminTools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", chatModel);
        body.put("messages", convo);
        body.put("stream", stream);
        body.put("think", false);
        body.put("keep_alive", "30m");
        body.put("options", ollama != null
            ? ollama.buildChatOptions(0.3, 1200, chatNumCtx)
            : Map.of("num_ctx", chatNumCtx, "num_predict", 1200, "temperature", 0.3));
        if (withTools) body.put("tools", toolDefinitions(includeAdminTools));
        return body;
    }

    static boolean looksLikeToolsUnsupported(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("does not support tools") || (m.contains("tools") && m.contains("400"));
    }

    public String buildSystemPrompt(ChatRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
            You are the AI assistant inside the 'Glasgow Property AI Agent', a local app that ranks houses for sale \
            around Greater Glasgow for a family buyer. Today is %s.
            
            RULES & CAPABILITIES:
            1. Property data comes ONLY from the local database via run_sql / search_properties / get_property / get_property_evidence. Never invent listings, prices, or addresses.
            2. When the user asks WHY or HOW a feature was marked (e.g. "why is property #1 marked with off-street parking", "how did you mark it as offstreet parking when property description doesn't say that", "where is the downstairs WC in house #2"):
               - Look up the property in the TOP RANKED RESULTS table below:
                 * "property #1", "the first property", or "first house" -> use the listing_id from Property #1.
                 * "property #2" -> use the listing_id from Property #2.
                 * Or if an address is mentioned (e.g. "Buchanan Gardens"), use the listing_id for that address.
               - NEVER ask the user to provide the listing_id when referring to property #1, #2, 'the first property', or an address shown on screen! Look it up yourself and call get_property_evidence immediately with that listing_id (optionally passing focus='<keyword>' e.g. 'parking', 'wc', 'garden').
               - From get_property_evidence, inspect metadataSource ('VISION_LLM', 'TEXT_LLM', or 'HEURISTIC'), metadataModel, extractedFeatures, visionAndReasoningTranscript, and stationParkingProfile.
               - Explain clearly whether the Vision LLM (gemma) analyzed the listing photos and floorplan images directly (e.g. photo 4 shows private tarmac driveway with dropped kerb), whether it was identified via floorplan layout or heuristic regex patterns, or whether it was found in the portal's key features.
            3. Station Parking & Accessibility Badges ("Free P&R (<Station>) • Cat A", "Paid Parking (<Station>) • Cat A", "Paid P&R (<Station>) • Cat A", "No Station Car Park (<Station>) • Cat A"):
               - These badges describe the **nearest ScotRail train station's Park & Ride car park and ORR step-free accessibility category** (Cat A = full step-free lifts/level access, Cat B1/B2 = partial/ramp access) — NOT the house's private driveway/off-street parking!
               - When asked about a station badge, station parking fees, spaces, or where that station is located, call get_station_info (or get_property / get_property_evidence) to report the station's exact location/coordinates, car park spaces, curated fee/operator summary, ORR accessibility meaning, and nearby free Park & Ride alternatives. For live/up-to-date tariffs or nearby street/commercial car parks, call web_search%s and cite the source URL.
            4. Full Application Access:
               - To launch a portal scrape for newly listed homes, call trigger_fetch.
               - To check running scrape progress, call get_job_status. To cancel it, call cancel_job.
               - To check recent system logs or error traces, call get_logs.
               - To shortlist, hide, add private buyer notes, or record viewing status, call update_buyer_workflow.
               - To pop open a property's detail/floorplan modal in the user's browser, call open_property_in_ui.
               - To clear or reset the active chat session history in the UI, call clear_session.
               - To change search criteria or filter cutoffs in the UI, call apply_filters.
            5. For external facts (mortgage interest rates, Scottish LBTT/ADS tax rules, current parking tariffs, news) call web_search%s, then cite the source URL.
            6. Be concise (a short paragraph or bullet points). Format prices in GBP (£).
            """.formatted(
                LocalDate.now(),
                webClient != null && webClient.isEnabled() ? "" : " (currently disabled)",
                webClient != null && webClient.isEnabled() ? " (and fetch_webpage for details)" : " (currently disabled)"
            ));

        if (sqlExecutor != null && sqlExecutor.isAvailable()) {
            sb.append("""

                DATABASE ACCESS: you can query the whole PostgreSQL database read-only with run_sql (one SELECT per call). \
                Prefer run_sql for counts, averages, price drops (previous_price_gbp > price_gbp), comparisons and any custom \
                filter; use search_properties for fuzzy text/semantic matching. Write valid PostgreSQL, always include LIMIT, \
                select only the columns you need (avoid the 'embedding', 'llm_response_log' and raw description columns unless \
                essential), and base answers strictly on returned rows. Note: station_free_parking is the nearest train station's \
                Park & Ride flag, whereas property-level parking/layout fields (drivewayCarCapacity, garageType, extractedHighlights) \
                live inside metadata_json (TEXT column — cast as metadata_json::jsonb in PostgreSQL). If a query errors, read the error and retry.
                SCHEMA (table(column type, ...)  -- row count):
                """);
            sb.append(sqlExecutor.describeSchema());
        }

        Map<String, Object> currentFilters = (request != null && request.filters() != null) ? request.filters() : Map.of();
        sb.append("\nCURRENT UI FILTERS (what the user currently has applied):\n");
        sb.append(truncate(safeJson(currentFilters), 1800)).append('\n');

        List<Map<String, Object>> top = (request == null || request.topResults() == null) ? List.of() : request.topResults();
        if (!top.isEmpty()) {
            sb.append("\nTOP RANKED RESULTS CURRENTLY SHOWN TO THE USER (best first):\n");
            int n = 1;
            for (Map<String, Object> r : top) {
                if (n > 10) break;
                Object targetObj = r.get("targetDestination");
                String targetLabel = !str(targetObj).isBlank()
                    ? str(targetObj)
                    : (!currentFilters.isEmpty() && !str(currentFilters.get("centerLocation")).isBlank()
                        ? str(currentFilters.get("centerLocation"))
                        : "Glasgow Central");
                String mode = str(r.get("bestTransitMode"));
                String stop = !str(r.get("transitStopName")).isBlank() ? str(r.get("transitStopName")) : str(r.get("station"));
                sb.append("Property #").append(n)
                  .append(" -> listing_id: \"").append(r.get("listingId")).append("\"")
                  .append(", Address: \"").append(r.get("address")).append("\"")
                  .append(", Price: £").append(r.get("priceGbp"))
                  .append(", Type: ").append(r.get("type"))
                  .append(", Score: ").append(r.get("score"))
                  .append(", Commute: ").append(r.get("doorToTargetMins")).append(" mins to ").append(targetLabel);
                if (!mode.isBlank() || !stop.isBlank()) {
                    sb.append(" via ");
                    if (!mode.isBlank()) {
                        sb.append(mode);
                        if (!stop.isBlank()) sb.append(" (").append(stop).append(")");
                    } else {
                        sb.append(stop);
                    }
                }
                Object catObj = r.get("stationAccessibilityCategory");
                Object spacesObj = r.get("stationParkingSpaces");
                Object freeObj = r.get("stationFreeParking");
                if (catObj != null || spacesObj != null || freeObj != null) {
                    boolean isFree = Boolean.TRUE.equals(freeObj);
                    int spaces = intOr(spacesObj, 0);
                    String pLabel = isFree ? "Free P&R (" + spaces + " sp)" : (spaces > 0 ? "Paid P&R (" + spaces + " sp)" : "No station car park");
                    String cat = str(catObj);
                    sb.append(" [Station: ").append(pLabel);
                    if (!cat.isBlank()) sb.append(", Cat ").append(cat);
                    sb.append("]");
                }
                sb.append('\n');
                n++;
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ tools

    public void setLogFilePath(Path logFilePath) {
        this.logFilePath = logFilePath != null ? logFilePath : Path.of("logs", "property-agent.log");
    }

    public List<Map<String, Object>> toolDefinitions() {
        return toolDefinitions(true);
    }

    public List<Map<String, Object>> toolDefinitions(boolean includeAdminTools) {
        return ChatToolSchemaRegistry.buildToolDefinitions(
            stationCommuteService != null,
            sqlExecutor != null && sqlExecutor.isAvailable(),
            scraperService != null,
            buyerWorkflowService != null,
            webClient != null && webClient.isEnabled(),
            includeAdminTools
        );
    }

    public String executeTool(String name, Map<String, Object> args, List<Map<String, Object>> actions) {
        return executeTool(name, args, actions, List.of());
    }

    public String executeTool(String name, Map<String, Object> args, List<Map<String, Object>> actions, List<Map<String, Object>> topResults) {
        return executeTool(name, args, actions, topResults, "");
    }

    public String executeTool(String name, Map<String, Object> args, List<Map<String, Object>> actions, List<Map<String, Object>> topResults, String userContextQuery) {
        return executeTool(name, args, actions, topResults, userContextQuery, CurrentUser.localAdmin());
    }

    public String executeTool(
            String name,
            Map<String, Object> args,
            List<Map<String, Object>> actions,
            List<Map<String, Object>> topResults,
            String userContextQuery,
            CurrentUser currentUser) {
        CurrentUser effectiveUser = currentUser != null ? currentUser : CurrentUser.localAdmin();
        try {
            return switch (name == null ? "" : name) {
                case "search_properties" -> toolSearchProperties(args);
                case "get_property" -> toolGetProperty(args, topResults);
                case "get_property_evidence" -> toolGetPropertyEvidence(args, topResults, userContextQuery);
                case "get_station_info" -> toolGetStationInfo(args);
                case "get_logs" -> effectiveUser.isAdmin()
                    ? toolGetLogs(args)
                    : errorJson("Administrator role required to view server logs.");
                case "apply_filters" -> toolApplyFilters(args, actions);
                case "run_sql" -> toolRunSql(args);
                case "trigger_fetch" -> toolTriggerFetch(args, actions, effectiveUser);
                case "get_job_status" -> toolGetJobStatus(args, effectiveUser);
                case "cancel_job" -> toolCancelJob(args, effectiveUser);
                case "update_buyer_workflow" -> toolUpdateBuyerWorkflow(args, actions, topResults, effectiveUser);
                case "open_property_in_ui" -> toolOpenPropertyInUi(args, actions, topResults);
                case "clear_session" -> toolClearSession(args, actions);
                case "web_search" -> toolWebSearch(args);
                case "fetch_webpage" -> toolFetchWebpage(args);
                default -> safeJson(Map.of("error", "Unknown tool: " + name));
            };
        } catch (Exception e) {
            log.warn("Chat tool '{}' failed: {}", name, e.getMessage());
            return errorJson(e.getMessage());
        }
    }

    private String toolSearchProperties(Map<String, Object> args) {
        if (jdbcClient == null) return "{\"error\":\"Database unavailable\"}";
        String query = str(args.get("query"));
        int limit = Math.min(15, Math.max(1, intOr(args.get("limit"), 8)));

        List<String> semanticIds = new ArrayList<>();
        if (!query.isBlank() && embeddingService != null) {
            try {
                Set<String> ids = new LinkedHashSet<>();
                for (PropertyEmbeddingService.SemanticSearchResult r : embeddingService.semanticSearch(query, 0.45, 40)) {
                    ids.add(r.listingId());
                }
                semanticIds.addAll(ids);
            } catch (Exception e) {
                log.warn("Semantic search unavailable for chat: {}", e.getMessage());
            }
        }

        StringBuilder sql = new StringBuilder("""
            SELECT listing_id, title, address, property_type, price_gbp, bedrooms,
                   nearest_station_name, estimated_door_to_central_mins, rightmove_url,
                   COUNT(*) OVER() AS total_matches
            FROM indexed_properties WHERE 1 = 1
            """);
        List<Object> params = new ArrayList<>();

        if (!semanticIds.isEmpty()) {
            sql.append(" AND listing_id IN (").append(String.join(",", semanticIds.stream().map(x -> "?").toList())).append(")");
            params.addAll(semanticIds);
        } else if (!query.isBlank()) {
            int kw = 0;
            for (String w : query.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
                if (w.length() < 3 || kw >= 4) continue;
                sql.append(" AND (LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(address) LIKE ? ESCAPE '\\' OR LOWER(raw_description) LIKE ? ESCAPE '\\')");
                String like = "%" + escapeSqlLike(w) + "%";
                params.add(like); params.add(like); params.add(like);
                kw++;
            }
        }
        int maxPrice = intOr(args.get("max_price"), 0);
        if (maxPrice > 0) { sql.append(" AND price_gbp <= ?"); params.add(maxPrice); }
        int minPrice = intOr(args.get("min_price"), 0);
        if (minPrice > 0) { sql.append(" AND price_gbp >= ?"); params.add(minPrice); }
        int minBeds = intOr(args.get("min_bedrooms"), 0);
        if (minBeds > 0) { sql.append(" AND bedrooms >= ?"); params.add(minBeds); }
        List<String> types = stringList(args.get("property_types")).stream()
            .filter(VALID_PROPERTY_TYPES::contains).map(t -> t.toLowerCase(Locale.ROOT)).toList();
        if (!types.isEmpty()) {
            sql.append(" AND LOWER(property_type) IN (").append(String.join(",", types.stream().map(x -> "?").toList())).append(")");
            params.addAll(types);
        }
        String area = str(args.get("area"));
        if (!area.isBlank()) {
            sql.append(" AND LOWER(address) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeSqlLike(area.toLowerCase(Locale.ROOT)) + "%");
        }
        if (semanticIds.isEmpty()) {
            sql.append(" ORDER BY price_gbp ASC LIMIT ?");
            params.add(limit);
        }

        final int[] totalMatchesRef = {0};
        List<Map<String, Object>> rows = jdbcClient.sql(sql.toString()).params(params).query((rs, i) -> {
            if (i == 0) {
                try {
                    totalMatchesRef[0] = rs.getInt("total_matches");
                } catch (Exception ignored) {
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("listingId", rs.getString("listing_id"));
            m.put("address", rs.getString("address"));
            m.put("type", rs.getString("property_type"));
            m.put("priceGbp", rs.getInt("price_gbp"));
            m.put("bedrooms", rs.getInt("bedrooms"));
            m.put("nearestStation", rs.getString("nearest_station_name"));
            m.put("doorToCentralMins", rs.getInt("estimated_door_to_central_mins"));
            m.put("url", rs.getString("rightmove_url"));
            return m;
        }).list();

        if (!semanticIds.isEmpty()) {
            rows = new ArrayList<>(rows);
            rows.sort((a, b) -> Integer.compare(semanticIds.indexOf((String) a.get("listingId")), semanticIds.indexOf((String) b.get("listingId"))));
        }
        List<Map<String, Object>> limited = rows.size() > limit ? rows.subList(0, limit) : rows;
        int totalMatches = totalMatchesRef[0] > 0 ? totalMatchesRef[0] : rows.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalMatches", totalMatches);
        out.put("properties", limited);
        return safeJson(out);
    }

    private String toolGetProperty(Map<String, Object> args, List<Map<String, Object>> topResults) {
        if (jdbcClient == null) return "{\"error\":\"Database unavailable\"}";
        String rawId = str(args.get("listing_id"));
        if (rawId.isBlank()) rawId = str(args.get("property_number"));
        if (rawId.isBlank()) rawId = str(args.get("index"));
        if (rawId.isBlank()) rawId = str(args.get("address"));
        String id = resolveListingId(rawId, topResults, jdbcClient);
        if (id.isBlank()) return "{\"error\":\"listing_id is required\"}";
        List<Map<String, Object>> rows = jdbcClient.sql("""
            SELECT listing_id, title, address, property_type, price_gbp, bedrooms, price_qualifier,
                   nearest_station_name, distance_to_station_miles, estimated_door_to_central_mins,
                   station_free_parking, station_accessibility_category, raw_description, metadata_json, rightmove_url
            FROM indexed_properties WHERE listing_id = ?
            """).param(id).query((rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("listingId", rs.getString("listing_id"));
                m.put("title", rs.getString("title"));
                m.put("address", rs.getString("address"));
                m.put("type", rs.getString("property_type"));
                m.put("priceGbp", rs.getInt("price_gbp"));
                m.put("priceQualifier", rs.getString("price_qualifier"));
                m.put("bedrooms", rs.getInt("bedrooms"));
                String nearestStation = rs.getString("nearest_station_name");
                m.put("nearestStation", nearestStation);
                m.put("distanceToStationMiles", doubleOr(rs.getObject("distance_to_station_miles"), 0.0));
                m.put("doorToCentralMins", rs.getInt("estimated_door_to_central_mins"));
                m.put("freeStationParking", Boolean.TRUE.equals(rs.getObject("station_free_parking")));
                String accessCat = rs.getString("station_accessibility_category");
                if (accessCat != null && !accessCat.isBlank()) {
                    m.put("stationAccessibilityCategory", accessCat);
                }
                if (stationCommuteService != null && nearestStation != null && !nearestStation.isBlank()) {
                    Map<String, Object> stationDetails = stationCommuteService.lookupStationDetails(nearestStation);
                    if (stationDetails != null) {
                        m.put("stationProfile", stationDetails);
                    }
                }
                String rawDesc = rs.getString("raw_description");
                m.put("description", truncate(rawDesc == null ? "" : rawDesc, 1500));
                String metaRaw = rs.getString("metadata_json");
                if (metaRaw != null && !metaRaw.isBlank()) {
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> parsedMeta = objectMapper.readValue(metaRaw, Map.class);
                        Object hl = parsedMeta.get("extractedHighlights");
                        if (hl instanceof List<?> hlList && hlList.size() > 10) {
                            parsedMeta = new LinkedHashMap<>(parsedMeta);
                            parsedMeta.put("extractedHighlights", hlList.subList(0, 10));
                        }
                        m.put("extractedMetadata", parsedMeta);
                    } catch (Exception ex) {
                        m.put("extractedMetadataRaw", truncate(metaRaw, 1200));
                    }
                }
                m.put("url", rs.getString("rightmove_url"));
                return m;
            }).list();
        return rows.isEmpty() ? "{\"error\":\"No property with that listing_id\"}" : safeJson(rows.get(0));
    }

    private String toolGetPropertyEvidence(Map<String, Object> args, List<Map<String, Object>> topResults, String userContextQuery) {
        if (jdbcClient == null) return "{\"error\":\"Database unavailable\"}";
        String rawId = str(args.get("listing_id"));
        if (rawId.isBlank()) rawId = str(args.get("property_number"));
        if (rawId.isBlank()) rawId = str(args.get("index"));
        if (rawId.isBlank()) rawId = str(args.get("address"));
        String id = resolveListingId(rawId, topResults, jdbcClient);
        if (id.isBlank()) return "{\"error\":\"listing_id is required\"}";
        String focus = str(args.get("focus"));
        String effectiveFocus = focus.isBlank() ? str(userContextQuery) : focus;
        List<Map<String, Object>> rows = jdbcClient.sql("""
            SELECT listing_id, title, address, property_type, price_gbp,
                   nearest_station_name, distance_to_station_miles, station_free_parking, station_accessibility_category,
                   metadata_source, metadata_model, analyzed_at,
                   metadata_json, llm_response_log, raw_description
            FROM indexed_properties WHERE listing_id = ?
            """).param(id).query((rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("listingId", rs.getString("listing_id"));
                m.put("title", rs.getString("title"));
                m.put("address", rs.getString("address"));
                m.put("propertyType", rs.getString("property_type"));
                m.put("priceGbp", rs.getInt("price_gbp"));
                String nearestStation = rs.getString("nearest_station_name");
                if (nearestStation != null && !nearestStation.isBlank()) {
                    m.put("nearestStation", nearestStation);
                    m.put("distanceToStationMiles", doubleOr(rs.getObject("distance_to_station_miles"), 0.0));
                    m.put("stationFreeParking", Boolean.TRUE.equals(rs.getObject("station_free_parking")));
                    String accessCat = rs.getString("station_accessibility_category");
                    if (accessCat != null && !accessCat.isBlank()) {
                        m.put("stationAccessibilityCategory", accessCat);
                    }
                    if (stationCommuteService != null) {
                        Map<String, Object> stationDetails = stationCommuteService.lookupStationDetails(nearestStation);
                        if (stationDetails != null) {
                            m.put("stationParkingProfile", stationDetails);
                        }
                    }
                }
                m.put("metadataSource", rs.getString("metadata_source")); // "VISION_LLM", "TEXT_LLM", "HEURISTIC"
                m.put("metadataModel", rs.getString("metadata_model"));
                m.put("analyzedAt", rs.getString("analyzed_at"));
                String metaRaw = rs.getString("metadata_json");
                try {
                    if (metaRaw != null && !metaRaw.isBlank()) {
                        m.put("extractedFeatures", objectMapper.readValue(metaRaw, Map.class));
                    }
                } catch (Exception e) {
                    m.put("extractedFeaturesRaw", metaRaw);
                }
                String llmLog = rs.getString("llm_response_log");
                m.put("visionAndReasoningTranscript", extractFocusedTranscript(llmLog, effectiveFocus, 3500));
                String rawDesc = rs.getString("raw_description");
                m.put("descriptionExcerpt", truncate(rawDesc == null ? "" : rawDesc, 1000));
                return m;
            }).list();
        return rows.isEmpty() ? safeJson(Map.of("error", "No property with listing_id " + id)) : safeJson(rows.get(0));
    }

    private String toolGetStationInfo(Map<String, Object> args) {
        if (stationCommuteService == null) {
            return "{\"error\":\"Station commute service unavailable in this environment\"}";
        }
        String stationName = str(args.get("station_name"));
        if (stationName.isBlank()) stationName = str(args.get("station"));
        if (stationName.isBlank()) return "{\"error\":\"station_name is required\"}";
        Map<String, Object> details = stationCommuteService.lookupStationDetails(stationName);
        if (details == null) {
            return "{\"error\":" + safeJson("No Greater Glasgow station found matching '" + stationName + "'") + "}";
        }
        return safeJson(details);
    }

    public static String extractFocusedTranscript(String llmLog, String focusQuery, int maxChars) {
        if (llmLog == null || llmLog.isBlank()) {
            return "No LLM transcript recorded (heuristic extraction used).";
        }
        int budget = Math.max(1000, maxChars);
        if (llmLog.length() <= budget) {
            return llmLog;
        }

        int jsonMarkerIdx = llmLog.indexOf("=== FINAL SYNTHESIZED LLM JSON");
        String bodyPart = jsonMarkerIdx >= 0 ? llmLog.substring(0, jsonMarkerIdx).trim() : llmLog;
        String jsonFooter = jsonMarkerIdx >= 0 ? llmLog.substring(jsonMarkerIdx).trim() : "";
        int maxFooterChars = Math.min(2000, budget / 3);
        if (jsonFooter.length() > maxFooterChars) {
            jsonFooter = truncate(jsonFooter, maxFooterChars);
        }
        String footerBlock = jsonFooter.isEmpty() ? "" : "\n\n" + jsonFooter;

        String[] lines = bodyPart.split("\\r?\\n");
        Set<String> keywords = extractFocusKeywords(focusQuery);
        int markerReserve = 200;
        int bodyBudget = Math.max(300, budget - footerBlock.length() - markerReserve);

        Set<Integer> selected = new TreeSet<>();
        int usedChars = 0;

        if (!keywords.isEmpty()) {
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (line.isBlank()) continue;
                if (lineContainsAny(line.toLowerCase(Locale.ROOT), keywords)) {
                    int cost = line.length() + 1;
                    if (usedChars + cost <= bodyBudget || selected.isEmpty()) {
                        selected.add(i);
                        usedChars += cost;
                    }
                }
            }
        }

        for (int i = 0; i < lines.length; i++) {
            if (selected.contains(i) || lines[i].isBlank()) continue;
            if (lines[i].startsWith("===") || lines[i].startsWith("Floorplan ")) {
                int cost = lines[i].length() + 1;
                if (usedChars + cost <= bodyBudget) {
                    selected.add(i);
                    usedChars += cost;
                }
            }
        }

        for (int i = 0; i < lines.length; i++) {
            if (selected.contains(i) || lines[i].isBlank()) continue;
            int cost = lines[i].length() + 1;
            if (usedChars + cost <= bodyBudget) {
                selected.add(i);
                usedChars += cost;
            }
        }

        StringBuilder bodyOut = new StringBuilder();
        int prevIdx = -1;
        for (int idx : selected) {
            if (prevIdx >= 0 && idx - prevIdx > 1) {
                int omitted = idx - prevIdx - 1;
                bodyOut.append("... [").append(omitted)
                       .append(" other photo/transcript line(s) omitted; pass focus='<keyword>' to inspect] ...\n");
            }
            bodyOut.append(lines[idx]).append('\n');
            prevIdx = idx;
        }
        if (prevIdx >= 0 && lines.length - 1 - prevIdx > 0) {
            int omitted = lines.length - 1 - prevIdx;
            bodyOut.append("... [").append(omitted)
                   .append(" other photo/transcript line(s) omitted; pass focus='<keyword>' to inspect] ...\n");
        }
        String bodyStr = bodyOut.toString().trim();
        int maxBodyAllowed = Math.max(0, budget - footerBlock.length());
        if (bodyStr.length() > maxBodyAllowed) {
            bodyStr = maxBodyAllowed <= 1 ? "" : bodyStr.substring(0, maxBodyAllowed - 1) + "…";
        }
        return (bodyStr + footerBlock).trim();
    }

    private static Set<String> extractFocusKeywords(String focusQuery) {
        if (focusQuery == null || focusQuery.isBlank()) return Set.of();
        Set<String> stopWords = Set.of(
            "the", "and", "for", "with", "why", "how", "was", "is", "are", "this", "that",
            "what", "where", "when", "who", "which", "property", "house", "home", "does",
            "did", "has", "have", "had", "marked", "mark", "show", "shows", "from", "into",
            "about", "not", "no", "it", "of", "in", "on", "to", "at", "by", "or", "first", "paid"
        );
        Set<String> keywords = new LinkedHashSet<>();
        for (String tok : focusQuery.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (tok.length() >= 2 && !stopWords.contains(tok)) {
                keywords.add(tok);
            }
        }
        String qLower = focusQuery.toLowerCase(Locale.ROOT);
        if (qLower.contains("park") || qLower.contains("driveway") || qLower.contains("garage") || qLower.contains("car")) {
            keywords.addAll(List.of("park", "driveway", "garage", "kerb", "car", "off-street", "off street", "vehicle", "bay"));
        }
        if (qLower.contains("wc") || qLower.contains("toilet") || qLower.contains("cloakroom") || qLower.contains("bath") || qLower.contains("ensuite")) {
            keywords.addAll(List.of("wc", "cloakroom", "toilet", "bathroom", "ensuite", "en-suite", "ground floor"));
        }
        if (qLower.contains("garden") || qLower.contains("lawn") || qLower.contains("patio") || qLower.contains("sightline") || qLower.contains("exten")) {
            keywords.addAll(List.of("garden", "lawn", "patio", "french", "bi-fold", "rear", "south", "fence", "deck", "sightline", "extend"));
        }
        if (qLower.contains("kitchen") || qLower.contains("utility") || qLower.contains("island")) {
            keywords.addAll(List.of("kitchen", "worktop", "diner", "island", "utility", "quartz", "cabinetry"));
        }
        if (qLower.contains("bed") || qLower.contains("study") || qLower.contains("office")) {
            keywords.addAll(List.of("bedroom", "king", "double", "wardrobe", "study", "office", "desk"));
        }
        return keywords;
    }

    private static boolean lineContainsAny(String lowerLine, Set<String> keywords) {
        for (String kw : keywords) {
            if (lowerLine.contains(kw)) return true;
        }
        return false;
    }

    private String toolGetLogs(Map<String, Object> args) {
        int lines = Math.min(250, Math.max(10, intOr(args.get("lines"), 80)));
        String filter = str(args.get("filter"));
        Path path = this.logFilePath;
        if (!Files.exists(path)) {
            return "{\"status\":\"No log file found yet.\"}";
        }
        try {
            File file = path.toFile();
            long seekStart;
            byte[] buffer;
            int bytesRead = 0;
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long fileLength = raf.length();
                if (fileLength <= 0) return "{\"lines\":[]}";
                seekStart = Math.max(0L, fileLength - 262144L); // last 256KB
                int targetLen = (int) (fileLength - seekStart);
                buffer = new byte[targetLen];
                raf.seek(seekStart);
                while (bytesRead < targetLen) {
                    int n = raf.read(buffer, bytesRead, targetLen - bytesRead);
                    if (n < 0) break;
                    bytesRead += n;
                }
            }
            if (bytesRead == 0) return "{\"lines\":[]}";
            String content = new String(buffer, 0, bytesRead, StandardCharsets.UTF_8);
            if (seekStart > 0) {
                // Drop leading partial line cleanly so logs don't start mid-character/mid-timestamp
                int firstNl = content.indexOf('\n');
                if (firstNl >= 0 && firstNl + 1 < content.length()) {
                    content = content.substring(firstNl + 1);
                }
            }
            String[] rawLines = content.split("\r?\n");
            List<String> matched = new ArrayList<>();
            String fLower = filter.toLowerCase(Locale.ROOT);
            for (String line : rawLines) {
                if (filter.isBlank() || line.toLowerCase(Locale.ROOT).contains(fLower)) {
                    matched.add(line);
                }
            }
            int start = Math.max(0, matched.size() - lines);
            List<String> candidateTail = matched.subList(start, matched.size());
            // Budget lines BEFORE JSON serialization so output is always valid JSON
            LinkedList<String> tail = new LinkedList<>();
            int charBudget = 6800;
            boolean truncated = false;
            for (int idx = candidateTail.size() - 1; idx >= 0; idx--) {
                String cleanLine = truncate(candidateTail.get(idx), 400);
                int cost = cleanLine.length() + 4;
                if (!tail.isEmpty() && charBudget - cost < 0) {
                    truncated = true;
                    break;
                }
                charBudget -= cost;
                tail.addFirst(cleanLine);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("lineCount", tail.size());
            out.put("lines", tail);
            if (truncated) out.put("truncated", true);
            if (!filter.isBlank()) out.put("filter", filter);
            return safeJson(out);
        } catch (Exception e) {
            return "{\"error\":" + safeJson("Error reading log tail: " + e.getMessage()) + "}";
        }
    }

    private String toolTriggerFetch(Map<String, Object> args, List<Map<String, Object>> actions, CurrentUser effectiveUser) {
        if (scraperService == null && scrapeJobCoordinator == null) {
            return "{\"error\":\"Scraper service unavailable in this environment\"}";
        }
        String center = str(args.get("center_location"));
        if (center.isBlank()) center = "Glasgow Central";
        double radius = Math.min(50.0, Math.max(0.5, doubleOr(args.get("radius_miles"), 15.0)));
        String provider = str(args.get("portal_provider"));
        if (provider.isBlank()) provider = str(args.get("provider"));
        if (provider.isBlank()) {
            provider = "all";
        } else {
            provider = provider.toLowerCase(Locale.ROOT);
            if (!Set.of("all", "rightmove", "onthemarket").contains(provider)) {
                return "{\"error\":" + safeJson("Invalid portal_provider '" + provider + "' (must be 'all', 'rightmove', or 'onthemarket')") + "}";
            }
        }
        List<String> types = stringList(args.get("property_types"));
        int maxPrice = Math.max(0, intOr(args.get("max_price"), 0));
        int minBeds = Math.max(0, intOr(args.get("min_bedrooms"), 0));

        if (scrapeJobCoordinator != null) {
            ScrapeJobCoordinator.SubmitOutcome outcome = scrapeJobCoordinator.submitScrapeRequest(
                effectiveUser,
                new ScrapeJobCoordinator.ScrapeSubmitRequest(
                    center, radius, provider, types.isEmpty() ? null : types, maxPrice, minBeds
                ),
                false
            );
            if (outcome.accepted()) {
                Map<String, Object> action = new LinkedHashMap<>();
                action.put("type", "fetch_started");
                action.put("centerLocation", center);
                action.put("radiusMiles", radius);
                actions.add(action);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("accepted", outcome.accepted());
            out.put("alreadyCovered", outcome.alreadyCovered());
            out.put("userLimitReached", outcome.userLimitReached());
            out.put("jobId", outcome.jobId());
            out.put("queuePosition", outcome.queuePosition());
            out.put("statusMessage", outcome.message());
            out.put("targetCenter", center);
            out.put("targetRadiusMiles", radius);
            return safeJson(out);
        }

        RightmoveScraperService.ScrapeJobStatus status = scraperService.startBackgroundScrape(
            center, radius, provider, types.isEmpty() ? null : types, maxPrice, minBeds
        );
        if (status.accepted()) {
            Map<String, Object> action = new LinkedHashMap<>();
            action.put("type", "fetch_started");
            action.put("centerLocation", center);
            action.put("radiusMiles", radius);
            actions.add(action);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", status.accepted());
        out.put("statusMessage", status.statusMessage());
        out.put("jobType", status.jobType());
        out.put("targetCenter", status.targetCenter());
        out.put("targetRadiusMiles", status.targetRadiusMiles());
        return safeJson(out);
    }

    private String toolGetJobStatus(Map<String, Object> args, CurrentUser effectiveUser) {
        if (scraperService == null && scrapeJobCoordinator == null) {
            return "{\"error\":\"Scraper service unavailable in this environment\"}";
        }
        if (scrapeJobCoordinator != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (scraperService != null) {
                out.put("activeWorker", scraperService.getScrapeJobStatus());
            }
            out.put("queue", scrapeJobCoordinator.getQueueSnapshotForUser(effectiveUser));
            return safeJson(out);
        }
        return safeJson(scraperService.getScrapeJobStatus());
    }

    private String toolCancelJob(Map<String, Object> args, CurrentUser effectiveUser) {
        if (scrapeJobCoordinator != null) {
            boolean cancelled = scrapeJobCoordinator.cancelActiveJob(effectiveUser);
            return cancelled
                ? "{\"status\":\"Cancellation requested for your active scrape job.\"}"
                : "{\"status\":\"No active scrape job running.\"}";
        }
        if (scraperService == null) return "{\"error\":\"Scraper service unavailable in this environment\"}";
        scraperService.cancelJob();
        return "{\"status\":\"Cancellation requested for active background scrape job.\"}";
    }

    private String toolUpdateBuyerWorkflow(
            Map<String, Object> args,
            List<Map<String, Object>> actions,
            List<Map<String, Object>> topResults,
            CurrentUser effectiveUser) {
        if (buyerWorkflowService == null) return "{\"error\":\"Buyer workflow service unavailable in this environment\"}";
        String rawId = str(args.get("listing_id"));
        if (rawId.isBlank()) rawId = str(args.get("property_number"));
        if (rawId.isBlank()) rawId = str(args.get("index"));
        if (rawId.isBlank()) rawId = str(args.get("address"));
        String listingId = resolveListingId(rawId, topResults, jdbcClient);
        if (listingId.isBlank() || listingId.length() > 128) {
            return "{\"error\":\"listing_id is required (max 128 characters)\"}";
        }
        String councilTax = str(args.get("council_tax_band")).toUpperCase(Locale.ROOT);
        if (!councilTax.isBlank() && !councilTax.matches("^[A-H]$")) {
            return "{\"error\":\"Invalid council_tax_band (must be A-H)\"}";
        }
        if (jdbcClient != null) {
            try {
                Long exists = jdbcClient.sql("SELECT COUNT(*) FROM indexed_properties WHERE listing_id = ?")
                    .param(listingId)
                    .query((rs, rowNum) -> rs.getLong(1))
                    .optional()
                    .orElse(0L);
                if (exists == null || exists == 0L) {
                    return "{\"error\":" + safeJson("Listing ID not found in database: " + listingId) + "}";
                }
            } catch (Exception dbEx) {
                log.warn("Workflow listing existence check failed for {}: {}", listingId, dbEx.getMessage());
                return errorJson("Could not verify listing existence: " + dbEx.getMessage());
            }
        }
        Boolean shortlisted = parseOptionalBoolean(args.get("shortlisted"));
        Boolean hidden = parseOptionalBoolean(args.get("hidden"));
        String rawVs = str(args.get("viewing_status")).toUpperCase(Locale.ROOT);
        String viewingStatus = VALID_VIEWING_STATUSES.contains(rawVs) ? rawVs : null;
        boolean hasNotesArg = args.containsKey("notes") || args.containsKey("buyer_notes");
        String notesVal = args.containsKey("notes")
            ? str(args.get("notes"))
            : (args.containsKey("buyer_notes") ? str(args.get("buyer_notes")) : null);
        Integer hrValuation = parseOptionalInt(args.get("home_report_valuation_gbp"));
        Double floorArea = parseOptionalDouble(args.get("floor_area_sqm"));

        BuyerWorkflowService.WorkflowUpdateRequest req = new BuyerWorkflowService.WorkflowUpdateRequest(
            shortlisted,
            hidden,
            viewingStatus,
            hasNotesArg ? notesVal : null,
            hrValuation,
            floorArea,
            councilTax.isBlank() ? null : councilTax
        );
        String userId = effectiveUser != null ? effectiveUser.userId() : CurrentUser.LOCAL_ADMIN_ID;
        BuyerWorkflowState updated = buyerWorkflowService.updateWorkflow(userId, listingId, req);
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("type", "refresh_workflow");
        action.put("listingId", listingId);
        actions.add(action);

        return safeJson(Map.of("status", "updated", "listingId", listingId, "workflow", updated));
    }

    private String toolOpenPropertyInUi(Map<String, Object> args, List<Map<String, Object>> actions, List<Map<String, Object>> topResults) {
        String rawId = str(args.get("listing_id"));
        if (rawId.isBlank()) rawId = str(args.get("property_number"));
        if (rawId.isBlank()) rawId = str(args.get("index"));
        if (rawId.isBlank()) rawId = str(args.get("address"));
        String listingId = resolveListingId(rawId, topResults, jdbcClient);
        if (listingId.isBlank()) return "{\"error\":\"listing_id is required\"}";
        actions.add(Map.of("type", "open_property", "listingId", listingId));
        return safeJson(Map.of("status", "queued", "note", "UI will open modal for listing " + listingId));
    }

    private String resolveListingId(String rawId, List<Map<String, Object>> topResults, JdbcClient client) {
        if (rawId == null) return "";
        String s = rawId.trim();
        if (s.isBlank()) return "";

        // Check if rawId is already a known listingId in topResults
        if (topResults != null) {
            for (Map<String, Object> r : topResults) {
                if (s.equalsIgnoreCase(str(r.get("listingId")))) {
                    return str(r.get("listingId"));
                }
            }
        }

        // Check if rawId specifies an index: "1", "#1", "property 1", "property #1", "first", etc.
        int index = parsePropertyIndex(s);
        if (index > 0) {
            if (topResults != null && index <= topResults.size()) {
                Object lid = topResults.get(index - 1).get("listingId");
                if (lid != null && !str(lid).isBlank()) {
                    return str(lid);
                }
            }
            if (client != null) {
                try {
                    List<String> ids = client.sql("SELECT listing_id FROM indexed_properties ORDER BY indexed_at DESC, listing_id ASC LIMIT 1 OFFSET ?")
                        .param(index - 1).query((rs, i) -> rs.getString("listing_id")).list();
                    if (!ids.isEmpty() && !ids.get(0).isBlank()) {
                        return ids.get(0);
                    }
                } catch (Exception e) {
                    log.debug("Failed resolving listing index {} from database: {}", index, e.getMessage());
                }
            }
        }

        // Check if rawId matches an address substring in topResults (require >= 3 chars to avoid false single-letter matches)
        if (topResults != null) {
            String sLower = s.toLowerCase(Locale.ROOT);
            if (sLower.length() >= 3) {
                for (Map<String, Object> r : topResults) {
                    String addr = str(r.get("address")).toLowerCase(Locale.ROOT);
                    if (!addr.isBlank() && (addr.contains(sLower) || sLower.contains(addr))) {
                        return str(r.get("listingId"));
                    }
                }
            }
        }

        return s;
    }

    private static int parsePropertyIndex(String text) {
        if (text == null) return -1;
        String clean = text.toLowerCase(Locale.ROOT).trim();
        if (clean.equals("first") || clean.equals("1st") || clean.equals("top")) return 1;
        if (clean.equals("second") || clean.equals("2nd")) return 2;
        if (clean.equals("third") || clean.equals("3rd")) return 3;
        if (clean.startsWith("property")) clean = clean.substring(8).trim();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();
        try {
            int n = Integer.parseInt(clean);
            return n > 0 && n <= 100 ? n : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private String toolClearSession(Map<String, Object> args, List<Map<String, Object>> actions) {
        actions.add(Map.of("type", "clear_session"));
        return "{\"status\":\"cleared\",\"note\":\"Active AI chat session and conversation history cleared.\"}";
    }

    private String toolApplyFilters(Map<String, Object> args, List<Map<String, Object>> actions) {
        Map<String, Object> filters = new LinkedHashMap<>();
        putInt(filters, args, "maxPrice", 0, 10_000_000);
        putInt(filters, args, "minBedrooms", 0, 15);
        putInt(filters, args, "maxDoorToCentralCommuteMins", 5, 240);
        putInt(filters, args, "minServicesPerHour", 0, 60);
        Double radius = parseOptionalDouble(args.get("radiusMiles"));
        if (radius != null && radius >= 0.5 && radius <= 50.0) {
            filters.put("radiusMiles", radius);
        }
        String center = str(args.get("centerLocation"));
        if (!center.isBlank()) filters.put("centerLocation", center);
        Boolean reqPr = parseOptionalBoolean(args.get("requireFreeStationParking"));
        if (reqPr != null) filters.put("requireFreeStationParking", reqPr);
        Boolean reqCatA = parseOptionalBoolean(args.get("requireStepFreeCategoryA"));
        if (reqCatA != null) filters.put("requireStepFreeCategoryA", reqCatA);
        if (args.containsKey("secondCenterLocation")) {
            filters.put("secondCenterLocation", str(args.get("secondCenterLocation")));
        }
        putInt(filters, args, "maxSecondCommuteMins", 5, 240);
        putInt(filters, args, "depositPct", 0, 100);
        Boolean ftb = parseOptionalBoolean(args.get("firstTimeBuyer"));
        if (ftb != null) filters.put("firstTimeBuyer", ftb);
        Boolean ads = parseOptionalBoolean(args.get("additionalDwelling"));
        if (ads != null) filters.put("additionalDwelling", ads);
        putInt(filters, args, "maxUpfrontCashGbp", 0, 10_000_000);
        putInt(filters, args, "offersOverPremiumPct", -20, 50);
        String workflowFilter = str(args.get("workflowFilter")).toUpperCase(Locale.ROOT);
        if (Set.of("ALL", "SHORTLISTED", "HIDDEN").contains(workflowFilter)) {
            filters.put("workflowFilter", workflowFilter);
        }
        List<String> types = stringList(args.get("propertyTypes")).stream().filter(VALID_PROPERTY_TYPES::contains).toList();
        if (!types.isEmpty()) filters.put("propertyTypes", types);
        List<String> modes = stringList(args.get("transportModes")).stream().filter(VALID_TRANSPORT_MODES::contains).toList();
        if (!modes.isEmpty()) filters.put("transportModes", modes);

        List<Map<String, String>> add = new ArrayList<>();
        if (args.get("addCriteria") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    String rule = str(m.get("rule"));
                    String pr = str(m.get("priority")).toUpperCase(Locale.ROOT);
                    if (!rule.isBlank()) add.add(Map.of("rule", truncate(rule, 200), "priority", VALID_PRIORITIES.contains(pr) ? pr : "HIGH"));
                }
            }
        }
        boolean clear = Boolean.TRUE.equals(parseOptionalBoolean(args.get("clearCriteria")));

        if (filters.isEmpty() && add.isEmpty() && !clear) return "{\"error\":\"No valid filter changes supplied\"}";

        Map<String, Object> action = new LinkedHashMap<>();
        action.put("type", "apply_filters");
        action.put("filters", filters);
        action.put("addCriteria", add);
        action.put("clearCriteria", clear);
        actions.add(action);
        return "{\"status\":\"queued\",\"note\":\"The UI will apply these changes and re-rank now.\",\"applied\":" + safeJson(action) + "}";
    }

    private String toolRunSql(Map<String, Object> args) throws Exception {
        if (sqlExecutor == null || !sqlExecutor.isAvailable()) return "{\"error\":\"Database unavailable\"}";
        String sql = str(args.get("sql"));
        try {
            ReadOnlySqlExecutor.QueryResult r = sqlExecutor.execute(sql);
            List<List<Object>> boundedRows = new ArrayList<>();
            int charBudget = 7000;
            boolean payloadTruncated = r.truncated();
            for (List<Object> row : r.rows()) {
                List<Object> sanitizedRow = new ArrayList<>(row.size());
                for (Object val : row) {
                    if (val instanceof String sv && sv.length() > 500) {
                        val = truncate(sv, 500);
                    }
                    sanitizedRow.add(val);
                }
                int rowCost = safeJson(sanitizedRow).length() + 2;
                if (!boundedRows.isEmpty() && charBudget - rowCost < 0) {
                    payloadTruncated = true;
                    break;
                }
                charBudget -= rowCost;
                boundedRows.add(sanitizedRow);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("columns", r.columns());
            out.put("rows", boundedRows);
            out.put("rowCount", r.rows().size());
            out.put("returnedRows", boundedRows.size());
            if (payloadTruncated) {
                out.put("truncated", true);
                out.put("note", "Result truncated at payload budget; add filters/LIMIT or aggregate.");
            }
            return safeJson(out);
        } catch (IllegalArgumentException rejected) {
            log.warn("Chat run_sql rejected ({}): {}", rejected.getMessage(), truncate(sql.replaceAll("\\s+", " "), 200));
            return "{\"error\":" + safeJson("Query rejected: " + rejected.getMessage()) + "}";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("Chat run_sql failed ({}): {}", truncate(msg.replaceAll("\\s+", " "), 200), truncate(sql.replaceAll("\\s+", " "), 200));
            return "{\"error\":" + safeJson("SQL error: " + truncate(msg.replaceAll("\\s+", " "), 400)) + "}";
        }
    }

    private String toolWebSearch(Map<String, Object> args) throws Exception {
        if (webClient == null || !webClient.isEnabled()) return "{\"error\":\"Web search is disabled\"}";
        String q = str(args.get("query"));
        if (q.isBlank()) return "{\"error\":\"query is required\"}";
        List<WebSearchClient.WebResult> results = webClient.search(q, 5);
        return safeJson(Map.of("query", q, "results", results));
    }

    private String toolFetchWebpage(Map<String, Object> args) throws Exception {
        if (webClient == null || !webClient.isEnabled()) return "{\"error\":\"Web access is disabled\"}";
        String url = str(args.get("url"));
        if (url.isBlank()) return "{\"error\":\"url is required\"}";
        return safeJson(Map.of("url", url, "text", webClient.fetchPageText(url)));
    }

    // ------------------------------------------------------------------ helpers

    private static Boolean parseOptionalBoolean(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(t) || "yes".equals(t) || "1".equals(t)) return Boolean.TRUE;
            if ("false".equals(t) || "no".equals(t) || "0".equals(t)) return Boolean.FALSE;
        }
        return null;
    }

    private static Integer parseOptionalInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            String t = s.trim().replace(",", "").replace("£", "");
            if (t.matches("-?\\d{1,9}")) {
                try { return Integer.parseInt(t); } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private static Double parseOptionalDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            String t = s.trim().replace(",", "");
            if (!t.isEmpty()) {
                try {
                    double d = Double.parseDouble(t);
                    if (Double.isFinite(d)) return d;
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private static void putInt(Map<String, Object> out, Map<String, Object> args, String key, int min, int max) {
        Integer i = parseOptionalInt(args.get(key));
        if (i != null && i >= min && i <= max) {
            out.put(key, i);
        }
    }

    static int intOr(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try { return Integer.parseInt(s.replaceAll("[^0-9-]", "")); } catch (NumberFormatException ignored) { }
        }
        return def;
    }

    static double doubleOr(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try { return Double.parseDouble(s.replaceAll("[^0-9.-]", "")); } catch (NumberFormatException ignored) { }
        }
        return def;
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    static List<String> stringList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> list) {
            for (Object o : list) {
                String s = str(o);
                if (s.isEmpty()) continue;
                for (String canon : VALID_PROPERTY_TYPES) if (canon.equalsIgnoreCase(s)) s = canon;
                for (String canon : VALID_TRANSPORT_MODES) if (canon.equalsIgnoreCase(s)) s = canon;
                out.add(s);
            }
        }
        return out;
    }

    private static String escapeSqlLike(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private String errorJson(String message) {
        return safeJson(Map.of("error", message != null ? message : "Unknown error"));
    }

    private String safeJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            String fallback = String.valueOf(o)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
            return "\"" + fallback + "\"";
        }
    }
}
