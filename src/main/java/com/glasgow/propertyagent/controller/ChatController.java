package com.glasgow.propertyagent.controller;

import com.glasgow.propertyagent.security.CurrentUser;
import com.glasgow.propertyagent.security.RequestUserContext;
import com.glasgow.propertyagent.service.ai.ChatAssistantService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
    private final ConcurrentHashMap<String, Semaphore> userStreamPermits = new ConcurrentHashMap<>();

    public ChatController(ChatAssistantService chatService) {
        this.chatService = chatService;
    }

    private Semaphore tryAcquireUserPermitIfBounded(CurrentUser user) {
        if (user == null || user.isAdmin()) {
            return null;
        }
        Semaphore userSem = userStreamPermits.computeIfAbsent(user.userId(), k -> new Semaphore(1));
        return userSem.tryAcquire() ? userSem : null;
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
    public ResponseEntity<?> chat(
            @RequestBody ChatAssistantService.ChatRequest request,
            HttpServletRequest httpRequest) {
        String validationError = validateChatRequest(request);
        if (validationError != null) {
            log.warn("POST /api/chat rejected: {}", validationError);
            return ResponseEntity.badRequest().body(Map.of("error", validationError));
        }
        CurrentUser currentUser = RequestUserContext.fromRequest(httpRequest);
        Semaphore userPermit = null;
        if (!currentUser.isAdmin()) {
            userPermit = tryAcquireUserPermitIfBounded(currentUser);
            if (userPermit == null) {
                log.warn("POST /api/chat rejected: user '{}' already has an active chat request", currentUser.userId());
                return ResponseEntity.status(429).body(Map.of(
                    "error", "You already have an active AI chat request running — please wait for it to finish."
                ));
            }
        }
        if (!streamPermits.tryAcquire()) {
            if (userPermit != null) userPermit.release();
            log.warn("POST /api/chat rejected: too many concurrent chat requests (max {})", MAX_CONCURRENT_STREAMS);
            return ResponseEntity.status(429).body(Map.of(
                "error", "Too many concurrent AI chat requests — please wait a moment and retry."
            ));
        }
        try {
            int msgCount = request.messages().size();
            int topCount = request.topResults() == null ? 0 : request.topResults().size();
            log.info("POST /api/chat received (user={}, role={}): messages={}, topResults={}, lastUserMsg='{}'",
                currentUser.userId(), currentUser.role(), msgCount, topCount, singleLinePreview(lastUserMessage(request), 200));
            long startMs = System.currentTimeMillis();
            ChatAssistantService.ChatResponse resp = chatService.chat(request, currentUser);
            long elapsed = System.currentTimeMillis() - startMs;
            log.info("POST /api/chat completed in {}ms: tools={}, actions={}, replyChars={}",
                elapsed,
                resp.toolTrace() == null ? 0 : resp.toolTrace().size(),
                resp.actions() == null ? 0 : resp.actions().size(),
                resp.reply() == null ? 0 : resp.reply().length());
            return ResponseEntity.ok(resp);
        } finally {
            streamPermits.release();
            if (userPermit != null) userPermit.release();
        }
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(
            @RequestBody ChatAssistantService.ChatRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        if (httpResponse != null) {
            httpResponse.setHeader("Cache-Control", "no-cache, no-transform");
            httpResponse.setHeader("X-Accel-Buffering", "no");
        }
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

        CurrentUser currentUser = RequestUserContext.fromRequest(httpRequest);
        Semaphore acquiredUserPermit = null;
        if (!currentUser.isAdmin()) {
            acquiredUserPermit = tryAcquireUserPermitIfBounded(currentUser);
            if (acquiredUserPermit == null) {
                log.warn("POST /api/chat/stream rejected: user '{}' already has an active stream", currentUser.userId());
                try {
                    String msg = "You already have an active AI chat stream running — please wait for it to finish.";
                    emitter.send(SseEmitter.event()
                        .name("error")
                        .data(Map.of("error", msg, "message", msg), MediaType.APPLICATION_JSON));
                } catch (Exception ex) {
                    log.debug("SSE per-user concurrency error send failed: {}", ex.getMessage());
                }
                emitter.complete();
                return emitter;
            }
        }
        final Semaphore userPermitRef = acquiredUserPermit;

        if (!streamPermits.tryAcquire()) {
            if (userPermitRef != null) userPermitRef.release();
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

        final Object emitterLock = new Object();
        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean permitReleased = new AtomicBoolean(false);
        final AtomicReference<Thread> workerThreadRef = new AtomicReference<>();
        Runnable releaseOnce = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                streamPermits.release();
                if (userPermitRef != null) {
                    userPermitRef.release();
                }
            }
        };
        Runnable cancelWorker = () -> {
            cancelled.set(true);
            Thread worker = workerThreadRef.get();
            if (worker != null) {
                worker.interrupt();
            }
        };
        Runnable safeComplete = () -> {
            synchronized (emitterLock) {
                if (completed.compareAndSet(false, true)) {
                    try {
                        emitter.complete();
                    } catch (Exception ex) {
                        log.debug("SSE complete notice: {}", ex.getMessage());
                    }
                }
            }
        };

        emitter.onCompletion(() -> {
            completed.set(true);
            cancelWorker.run();
        });
        emitter.onTimeout(() -> {
            cancelWorker.run();
            safeComplete.run();
        });
        emitter.onError(ex -> {
            completed.set(true);
            cancelWorker.run();
        });

        int msgCount = request.messages().size();
        int topCount = request.topResults() == null ? 0 : request.topResults().size();
        log.info("POST /api/chat/stream started: messages={}, topResults={}, lastUserMsg='{}'",
            msgCount, topCount, singleLinePreview(lastUserMessage(request), 200));

        try {
            Thread.ofVirtual().name("chat-sse-worker").start(() -> {
                workerThreadRef.set(Thread.currentThread());
                if (cancelled.get()) {
                    releaseOnce.run();
                    return;
                }
                long startMs = System.currentTimeMillis();
                try {
                    chatService.chat(request, currentUser, (eventType, payload) -> {
                        if (cancelled.get() || completed.get()) return;
                        synchronized (emitterLock) {
                            if (cancelled.get() || completed.get()) return;
                            try {
                                emitter.send(SseEmitter.event()
                                    .name(eventType)
                                    .data(payload, MediaType.APPLICATION_JSON));
                            } catch (Exception ex) {
                                completed.set(true);
                                cancelWorker.run();
                                log.debug("SSE event '{}' send closed stream: {}", eventType, ex.getMessage());
                            }
                        }
                    }, cancelled::get);
                    if (!cancelled.get()) {
                        safeComplete.run();
                    }
                    log.info("POST /api/chat/stream completed in {}ms (cancelled={})",
                        System.currentTimeMillis() - startMs, cancelled.get());
                } catch (Exception e) {
                    long elapsed = System.currentTimeMillis() - startMs;
                    log.warn("POST /api/chat/stream failed after {}ms: {}", elapsed, e.getMessage(), e);
                    if (!cancelled.get() && !completed.get()) {
                        String errMsg = e.getMessage() != null ? e.getMessage() : "Chat stream failed";
                        synchronized (emitterLock) {
                            if (!cancelled.get() && !completed.get()) {
                                try {
                                    emitter.send(SseEmitter.event()
                                        .name("error")
                                        .data(Map.of("error", errMsg, "message", errMsg), MediaType.APPLICATION_JSON));
                                } catch (Exception ex) {
                                    log.debug("SSE error event send failed: {}", ex.getMessage());
                                }
                            }
                        }
                        safeComplete.run();
                    }
                } finally {
                    workerThreadRef.compareAndSet(Thread.currentThread(), null);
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
