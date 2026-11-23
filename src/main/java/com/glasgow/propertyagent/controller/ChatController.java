package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.service.ai.ChatAssistantService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * REST entry point for the AI chat assistant. The browser posts the conversation plus the currently applied
 * filters and top ranked results; the reply may carry UI actions (e.g. apply_filters) for the frontend to run.
 * Supports both synchronous JSON (POST /api/chat) and live tool/status SSE streaming (POST /api/chat/stream).
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ChatAssistantService chatService;

    public ChatController(ChatAssistantService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public ResponseEntity<?> chat(@RequestBody ChatAssistantService.ChatRequest request) {
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            log.warn("POST /api/chat rejected: messages are required");
            return ResponseEntity.badRequest().body(Map.of("error", "messages are required"));
        }
        int msgCount = request.messages().size();
        int topCount = request.topResults() == null ? 0 : request.topResults().size();
        log.info("POST /api/chat received: messages={}, topResults={}, lastUserMsg='{}'",
            msgCount, topCount, singleLinePreview(lastUserMessage(request), 200));
        long startMs = System.currentTimeMillis();
        ChatAssistantService.ChatResponse resp = chatService.chat(request);
        long elapsed = System.currentTimeMillis() - startMs;
        log.info("POST /api/chat completed in {}ms: tools={}, actions={}, replyChars={}",
            elapsed,
            resp.toolTrace() == null ? 0 : resp.toolTrace().size(),
            resp.actions() == null ? 0 : resp.actions().size(),
            resp.reply() == null ? 0 : resp.reply().length());
        return ResponseEntity.ok(resp);
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatAssistantService.ChatRequest request) {
        SseEmitter emitter = new SseEmitter(180_000L);
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            log.warn("POST /api/chat/stream rejected: messages are required");
            try {
                emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of("error", "messages are required", "message", "messages are required"), MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                log.warn("SSE validation error send failed: {}", ex.getMessage());
            }
            emitter.complete();
            return emitter;
        }

        int msgCount = request.messages().size();
        int topCount = request.topResults() == null ? 0 : request.topResults().size();
        log.info("POST /api/chat/stream started: messages={}, topResults={}, lastUserMsg='{}'",
            msgCount, topCount, singleLinePreview(lastUserMessage(request), 200));

        Thread.ofVirtual().name("chat-sse-worker").start(() -> {
            long startMs = System.currentTimeMillis();
            try {
                chatService.chat(request, (eventType, payload) -> {
                    try {
                        emitter.send(SseEmitter.event()
                            .name(eventType)
                            .data(payload, MediaType.APPLICATION_JSON));
                    } catch (Exception ex) {
                        log.warn("SSE event '{}' send failed: {}", eventType, ex.getMessage());
                    }
                });
                emitter.complete();
                log.info("POST /api/chat/stream completed in {}ms", System.currentTimeMillis() - startMs);
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - startMs;
                log.warn("POST /api/chat/stream failed after {}ms: {}", elapsed, e.getMessage(), e);
                String errMsg = e.getMessage() != null ? e.getMessage() : "Chat stream failed";
                try {
                    emitter.send(SseEmitter.event()
                        .name("error")
                        .data(Map.of("error", errMsg, "message", errMsg), MediaType.APPLICATION_JSON));
                } catch (Exception ex) {
                    log.warn("SSE error event send failed: {}", ex.getMessage());
                }
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    private static String lastUserMessage(ChatAssistantService.ChatRequest request) {
        if (request == null || request.messages() == null) return "";
        List<ChatAssistantService.ChatMessage> msgs = request.messages();
        for (int i = msgs.size() - 1; i >= 0; i--) {
            ChatAssistantService.ChatMessage m = msgs.get(i);
            if (m != null && !"assistant".equalsIgnoreCase(m.role()) && m.content() != null && !m.content().isBlank()) {
                return m.content();
            }
        }
        return "";
    }

    private static String singleLinePreview(String text, int maxChars) {
        if (text == null || text.isBlank()) return "";
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars) + "…";
    }
}
