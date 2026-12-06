package com.glasgow.propertyagent;

import com.glasgow.propertyagent.service.ai.LlamaCppApiClient;
import com.glasgow.propertyagent.service.ai.OllamaApiClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LlamaCppApiClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void translatesVisionJsonSchemaThinkOptionAndNormalizesSyncResponse() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            String resp = """
                {
                  "id": "chatcmpl-1",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "content": "{\\"hasDownstairsWc\\":true}",
                        "reasoning_content": "Saw ground floor WC on plan"
                      },
                      "finish_reason": "stop"
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 120,
                    "completion_tokens": 14
                  }
                }
                """;
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        LlamaCppApiClient client = new LlamaCppApiClient(objectMapper, baseUrl, baseUrl);
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("model", "gemma4:e2b");
            req.put("think", false);
            req.put("options", Map.of("temperature", 0.1, "num_predict", 512));
            req.put("format", Map.of("type", "object", "properties", Map.of("hasDownstairsWc", Map.of("type", "boolean"))));
            req.put("messages", List.of(Map.of(
                "role", "user",
                "content", "Inspect floorplan and photo",
                "images", List.of("iVBORw0KGgo=", "/9j/4AAQSkZJRg==")
            )));

            JsonNode normalized = client.postChatJson(req);
            assertEquals("{\"hasDownstairsWc\":true}", normalized.path("message").path("content").asString());
            assertEquals("Saw ground floor WC on plan", normalized.path("message").path("thinking").asString());
            assertEquals("stop", normalized.path("done_reason").asString());
            assertEquals(120, normalized.path("prompt_eval_count").asInt());
            assertEquals(14, normalized.path("eval_count").asInt());

            JsonNode sent = objectMapper.readTree(capturedBody.get());
            assertEquals("gemma4:e2b", sent.path("model").asString());
            assertEquals(512, sent.path("max_tokens").asInt());
            assertFalse(sent.path("chat_template_kwargs").path("enable_thinking").asBoolean(true));
            assertEquals("json_schema", sent.path("response_format").path("type").asString());

            JsonNode parts = sent.path("messages").path(0).path("content");
            assertTrue(parts.isArray());
            assertEquals(3, parts.size());
            assertEquals("text", parts.get(0).path("type").asString());
            assertTrue(parts.get(1).path("image_url").path("url").asString().startsWith("data:image/png;base64,"));
            assertTrue(parts.get(2).path("image_url").path("url").asString().startsWith("data:image/jpeg;base64,"));
        } finally {
            client.shutdown();
            server.stop(0);
        }
    }

    @Test
    void streamsSseTokensAndMergesChunkedToolCalls() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String sse = ""
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Checking \"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Found \"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"2 houses\",\"tool_calls\":[{\"index\":0,\"id\":\"call_42\",\"type\":\"function\",\"function\":{\"name\":\"search_properties\",\"arguments\":\"{\\\"maxPrice\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"350000}\"}}]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":88,\"completion_tokens\":21}}\n\n"
                + "data: [DONE]\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        LlamaCppApiClient client = new LlamaCppApiClient(objectMapper, baseUrl, baseUrl);
        try {
            List<String> contentChunks = new ArrayList<>();
            List<String> thinkingChunks = new ArrayList<>();
            Map<String, Object> req = Map.of(
                "model", "gemma4:e2b",
                "messages", List.of(Map.of("role", "user", "content", "Find houses under 350k")),
                "tools", List.of(Map.of("type", "function", "function", Map.of("name", "search_properties")))
            );

            JsonNode agg = client.postChatStream(req, (c, t) -> {
                if (c != null && !c.isEmpty()) contentChunks.add(c);
                if (t != null && !t.isEmpty()) thinkingChunks.add(t);
            }, () -> false);

            assertEquals(List.of("Found ", "2 houses"), contentChunks);
            assertEquals(List.of("Checking "), thinkingChunks);
            assertEquals("Found 2 houses", agg.path("message").path("content").asString());
            assertEquals("Checking ", agg.path("message").path("thinking").asString());
            assertEquals("tool_calls", agg.path("done_reason").asString());
            assertEquals(88, agg.path("prompt_eval_count").asInt());
            assertEquals(21, agg.path("eval_count").asInt());

            JsonNode tc = agg.path("message").path("tool_calls").get(0);
            assertEquals("call_42", tc.path("id").asString());
            assertEquals("search_properties", tc.path("function").path("name").asString());
            assertEquals("{\"maxPrice\":350000}", tc.path("function").path("arguments").asString());
        } finally {
            client.shutdown();
            server.stop(0);
        }
    }

    @Test
    void translatesMultiTurnAssistantAndToolMessagesAndOrdersCpuEmbeddingsByIndex() throws Exception {
        HttpServer embedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        embedServer.createContext("/v1/embeddings", exchange -> {
            // Return out-of-order index=1 then index=0 to verify sorting by index
            String resp = """
                {
                  "object": "list",
                  "data": [
                    {"object":"embedding","index":1,"embedding":[0.4, 0.5, 0.6]},
                    {"object":"embedding","index":0,"embedding":[0.1, 0.2, 0.3]}
                  ]
                }
                """;
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        embedServer.start();
        String embedUrl = "http://127.0.0.1:" + embedServer.getAddress().getPort();
        LlamaCppApiClient client = new LlamaCppApiClient(objectMapper, "http://127.0.0.1:9", embedUrl);
        try {
            Map<String, Object> multiTurnReq = Map.of(
                "model", "gemma4:e2b",
                "messages", List.of(
                    Map.of("role", "user", "content", "Find homes"),
                    Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                        Map.of("id", "c1", "function", Map.of("name", "search_properties", "arguments", Map.of("maxPrice", 320000)))
                    )),
                    Map.of("role", "tool", "tool_name", "search_properties", "tool_call_id", "c1", "content", "{\"count\":3}")
                )
            );
            Map<String, Object> converted = client.buildOpenAiChatRequest(multiTurnReq, false);
            JsonNode root = objectMapper.valueToTree(converted);
            assertEquals("{\"maxPrice\":320000}",
                root.path("messages").path(1).path("tool_calls").path(0).path("function").path("arguments").asString());
            assertEquals("c1", root.path("messages").path(2).path("tool_call_id").asString());
            assertEquals("search_properties", root.path("messages").path(2).path("name").asString());

            List<float[]> vectors = client.embedBatch("nomic-embed-text", List.of("first", "second"));
            assertEquals(2, vectors.size());
            assertArrayEquals(new float[]{0.1f, 0.2f, 0.3f}, vectors.get(0), 0.0001f);
            assertArrayEquals(new float[]{0.4f, 0.5f, 0.6f}, vectors.get(1), 0.0001f);
        } finally {
            client.shutdown();
            embedServer.stop(0);
        }
    }

    @Test
    void ollamaApiClientRoutesFullDualLlamaCppAndHybridConfigs() throws Exception {
        HttpServer chatServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatServer.createContext("/v1/models", exchange -> {
            byte[] out = "{\"data\":[{\"id\":\"gemma4:e2b\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        chatServer.createContext("/v1/chat/completions", exchange -> {
            byte[] out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"via llamacpp\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        chatServer.start();

        HttpServer embedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        embedServer.createContext("/v1/models", exchange -> {
            byte[] out = "{\"data\":[{\"id\":\"nomic-embed-text\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        embedServer.createContext("/v1/embeddings", exchange -> {
            byte[] out = "{\"data\":[{\"index\":0,\"embedding\":[0.75,0.25]}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        embedServer.start();

        String chatUrl = "http://127.0.0.1:" + chatServer.getAddress().getPort();
        String embedUrl = "http://127.0.0.1:" + embedServer.getAddress().getPort();
        LlamaCppApiClient llamaClient = new LlamaCppApiClient(objectMapper, chatUrl, embedUrl);
        OllamaApiClient routedClient = new OllamaApiClient(objectMapper, "http://127.0.0.1:9");
        routedClient.configureAiProviders("llamacpp", "llamacpp", llamaClient);
        try {
            assertTrue(routedClient.isLlamaCppChatActive());
            assertEquals("llama.cpp", routedClient.getActiveChatProviderLabel());
            assertEquals(chatUrl, routedClient.getBaseUrl());
            assertEquals(List.of("gemma4:e2b", "nomic-embed-text"), routedClient.fetchInstalledModels());
            assertTrue(routedClient.isModelInstalled("gemma4:e2b"));
            assertTrue(routedClient.isModelInstalled("nomic-embed-text"));

            JsonNode chatResp = routedClient.postChatJson(Map.of(
                "model", "gemma4:e2b",
                "messages", List.of(Map.of("role", "user", "content", "hi"))
            ));
            assertEquals("via llamacpp", chatResp.path("message").path("content").asString());

            List<float[]> vecs = routedClient.embedBatch("nomic-embed-text", List.of("hello"));
            assertEquals(1, vecs.size());
            assertArrayEquals(new float[]{0.75f, 0.25f}, vecs.get(0), 0.0001f);

            // Hybrid mode: chat on offline Ollama (:9), CPU embed on llama.cpp
            routedClient.configureAiProviders("ollama", "llamacpp", llamaClient);
            assertFalse(routedClient.isLlamaCppChatActive());
            assertEquals("Ollama", routedClient.getActiveChatProviderLabel());
            assertNull(routedClient.fetchInstalledModels());
            assertTrue(routedClient.isModelInstalled("nomic-embed-text"),
                "CPU embedding model must still be detected when chat server is separate");
            assertEquals(1, routedClient.embedBatch("nomic-embed-text", List.of("hybrid")).size());
        } finally {
            routedClient.shutdown();
            llamaClient.shutdown();
            chatServer.stop(0);
            embedServer.stop(0);
        }
    }
}
