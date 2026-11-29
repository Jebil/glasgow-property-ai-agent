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
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * REST entry point for the AI chat assistant. The browser posts the conversation plus the currently applied
 * filters and top ranked results; the reply may carry UI actions (e.g. apply_filters) for the frontend to run.
 * Supports both synchronous JSON (POST /api/chat) and live tool/status SSE streaming (POST /api/chat/stream).
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final int MAX_CONCURRENT_STREAMS = 4;
    private static final int MAX_CHAT_MESSAGES = 50;
    private static final int MAX_CHAT_MESSAGE_CHARS = 100_000;

    private final ChatAssistantService chatService;
    private final Semaphore streamPermits = new Semaphore(MAX_CONCURRENT_STREAMS);

    public ChatController(ChatAssistantService chatService) {
        this.chatService = chatService;
    }

    private static String validateChatRequest(ChatAssistantService.ChatRequest request) {
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            return "messages are required";
        }
        if (request.messages().size() > MAX_CHAT_MESSAGES) {
            return "Too many messages (max " + MAX_CHAT_MESSAGES + ")";
        }
        long totalChars = 0L;
        for (ChatAssistantService.ChatMessage msg : request.messages()) {
            if (msg != null && msg.content() != null) {
                totalChars += msg.content().length();
                if (totalChars > MAX_CHAT_MESSAGE_CHARS) {
                    return "Total chat message length exceeds " + MAX_CHAT_MESSAGE_CHARS + " characters";
                }
            }
        }
        return null;
    }

    @PostMapping
    public ResponseEntity<?> chat(@RequestBody ChatAssistantService.ChatRequest request) {
        String validationError = validateChatRequest(request);
        if (validationError != null) {
            log.warn("POST /api/chat rejected: {}", validationError);
            return ResponseEntity.badRequest().body(Map.of("error", validationError));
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
        String validationError = validateChatRequest(request);
        if (validationError != null) {
            log.warn("POST /api/chat/stream rejected: {}", validationError);
            try {
                emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of("error", validationError, "message", validationError), MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                log.warn("SSE validation error send failed: {}", ex.getMessage());
            }
            emitter.complete();
            return emitter;
        }

        if (!streamPermits.tryAcquire()) {
            log.warn("POST /api/chat/stream rejected: too many concurrent streams (max {})", MAX_CONCURRENT_STREAMS);
            try {
                String msg = "Too many concurrent AI chat streams — please wait a moment and retry.";
                emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of("error", msg, "message", msg), MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                log.debug("SSE concurrency error send failed: {}", ex.getMessage());
            }
            emitter.complete();
            return emitter;
        }

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean permitReleased = new AtomicBoolean(false);
        Runnable releaseOnce = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                streamPermits.release();
            }
        };

        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> {
            cancelled.set(true);
            try {
                emitter.complete();
            } catch (Exception ex) {
                log.debug("SSE complete failed on chat stream timeout: {}", ex.getMessage());
            }
        });
        emitter.onError(ex -> cancelled.set(true));

        int msgCount = request.messages().size();
        int topCount = request.topResults() == null ? 0 : request.topResults().size();
        log.info("POST /api/chat/stream started: messages={}, topResults={}, lastUserMsg='{}'",
            msgCount, topCount, singleLinePreview(lastUserMessage(request), 200));

        try {
            Thread.ofVirtual().name("chat-sse-worker").start(() -> {
                long startMs = System.currentTimeMillis();
                try {
                    chatService.chat(request, (eventType, payload) -> {
                        if (cancelled.get()) return;
                        try {
                            emitter.send(SseEmitter.event()
                                .name(eventType)
                                .data(payload, MediaType.APPLICATION_JSON));
                        } catch (Exception ex) {
                            cancelled.set(true);
                            log.debug("SSE event '{}' send closed stream: {}", eventType, ex.getMessage());
                        }
                    }, cancelled::get);
                    if (!cancelled.get()) {
                        emitter.complete();
                    }
                    log.info("POST /api/chat/stream completed in {}ms (cancelled={})",
                        System.currentTimeMillis() - startMs, cancelled.get());
                } catch (Exception e) {
                    long elapsed = System.currentTimeMillis() - startMs;
                    log.warn("POST /api/chat/stream failed after {}ms: {}", elapsed, e.getMessage(), e);
                    if (!cancelled.get()) {
                        String errMsg = e.getMessage() != null ? e.getMessage() : "Chat stream failed";
                        try {
                            emitter.send(SseEmitter.event()
                                .name("error")
                                .data(Map.of("error", errMsg, "message", errMsg), MediaType.APPLICATION_JSON));
                        } catch (Exception ex) {
                            log.debug("SSE error event send failed: {}", ex.getMessage());
                        }
                        try {
                            emitter.complete();
                        } catch (Exception completeEx) {
                            log.debug("SSE complete failed after error event: {}", completeEx.getMessage());
                        }
                    }
                } finally {
                    releaseOnce.run();
                }
            });
        } catch (Throwable t) {
            releaseOnce.run();
            throw t;
        }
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
