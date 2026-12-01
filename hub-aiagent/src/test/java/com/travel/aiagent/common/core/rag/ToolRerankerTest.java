package com.travel.aiagent.common.core.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ToolReranker} 协议切换与重排逻辑单元测试。
 */
class ToolRerankerTest {

    @Test
    void openRouterProtocolUsesV1RerankAndReordersByIndex() throws IOException {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {
                      "id": "rerank-test",
                      "model": "nvidia/nemotron-3.5-rerank-8b:free",
                      "results": [
                        {"index": 1, "relevance_score": 0.92},
                        {"index": 0, "relevance_score": 0.15}
                      ]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            MockEnvironment env = new MockEnvironment()
                    .withProperty("tool-rerank.model", "openrouter.models.nemotron-rerank")
                    .withProperty("openrouter.api-key", "test-key")
                    .withProperty("openrouter.endpoint", "http://localhost:" + port + "/api")
                    .withProperty("openrouter.models.nemotron-rerank", "nvidia/nemotron-3.5-rerank-8b:free");

            ToolReranker reranker = new ToolReranker(env);
            List<Document> candidates = List.of(
                    new Document("doc-a"),
                    new Document("doc-b")
            );

            List<Document> ranked = reranker.rerank("测试问题", candidates);

            assertEquals("/api/v1/rerank", capturedPath.get());
            assertTrue(capturedBody.get().contains("\"query\":\"测试问题\""));
            assertTrue(capturedBody.get().contains("\"top_n\":2"));
            assertFalse(capturedBody.get().contains("\"input\""));
            assertEquals(2, ranked.size());
            assertEquals("doc-b", ranked.get(0).getText());
            assertEquals(0.92, (Double) ranked.get(0).getMetadata().get("rerank_score"), 1e-6);
            assertEquals("doc-a", ranked.get(1).getText());
            assertEquals(0.15, (Double) ranked.get(1).getMetadata().get("rerank_score"), 1e-6);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rerankFailsOpenWhenEndpointErrors() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("tool-rerank.model", "openrouter.models.nemotron-rerank")
                .withProperty("openrouter.api-key", "test-key")
                .withProperty("openrouter.endpoint", "http://127.0.0.1:1/api")
                .withProperty("openrouter.models.nemotron-rerank", "nvidia/nemotron-3.5-rerank-8b:free");

        ToolReranker reranker = new ToolReranker(env);
        List<Document> candidates = List.of(new Document("doc-a"), new Document("doc-b"));

        List<Document> ranked = reranker.rerank("query", candidates);
        assertEquals(candidates, ranked);
    }
}
