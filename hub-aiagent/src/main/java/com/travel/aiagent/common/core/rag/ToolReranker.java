package com.travel.aiagent.common.core.rag;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.travel.aiagent.common.config.ModelPoolRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 工具召回重排器（Cross-Encoder 重排）
 *
 * <p>多路召回（Dense + Sparse）拿到候选池后，用专门的 Rerank 模型对
 * (query, 候选工具) 逐对打分，把真正相关的工具排到前面，弥补双塔召回
 * 丢失的细粒度语义交互。
 *
 * <p>兼容两种 Rerank 协议（按 provider / endpoint 自动识别）：
 * <ul>
 *   <li>标准 / OpenRouter（默认）：{@code POST {endpoint}/v1/rerank}</li>
 *   <li>DashScope 原生：{@code POST {scheme+host}/api/v1/services/rerank/text-rerank/text-rerank}</li>
 * </ul>
 *
 * <p>配置（引用模型池路径，与 ChatClientConfig 相同的解析逻辑）：
 * <pre>
 *   tool-rerank.model: openrouter.models.nemotron-rerank
 * </pre>
 * 未配置 tool-rerank.model 时本组件不启用（@ConditionalOnProperty），
 * 召回通道不调用重排，保持原行为。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "tool-rerank.model")
public class ToolReranker {

    private static final String OPENROUTER_RERANK_PATH = "/v1/rerank";
    private static final String DASHSCOPE_RERANK_PATH = "/api/v1/services/rerank/text-rerank/text-rerank";

    private final String model;
    private final String apiKey;
    private final String rerankUrl;
    private final boolean dashScopeProtocol;
    private final RestClient restClient;

    public ToolReranker(Environment environment) {
        ModelPoolRef ref = ModelPoolRef.resolve(environment, "tool-rerank.model");
        this.model = ref.model();
        this.apiKey = ref.apiKey();
        this.dashScopeProtocol = isDashScopeProvider(ref);
        this.rerankUrl = buildRerankUrl(ref.endpoint(), dashScopeProtocol);
        this.restClient = RestClient.builder().build();

        log.info("[ToolRerank] 初始化 | provider={} | model={} | protocol={} | rerankUrl={}",
                ref.provider(), model, dashScopeProtocol ? "dashscope" : "standard", rerankUrl);
    }

    /**
     * 对候选工具重排：调用 Rerank API 按 (query, 工具描述) 相关性打分，
     * 按分数降序返回全部候选（截断由调用方 FINAL_TOP_K 负责），
     * 分数写入 metadata["rerank_score"] 供评测/日志使用。
     *
     * <p>fail-open：重排异常时原样返回候选（召回不因重排挂掉）。
     */
    public List<Document> rerank(String query, List<Document> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return candidates;
        }

        List<String> texts = candidates.stream().map(Document::getText).toList();
        String body = JSON.toJSONString(buildRequestBody(query, texts));

        try {
            String resp = restClient.post()
                    .uri(rerankUrl)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);

            JSONArray results = extractResults(JSON.parseObject(resp));
            if (results == null) {
                log.warn("[ToolRerank] 响应缺少 results 字段，返回原始候选 | query={}", query);
                return candidates;
            }

            // 按结果顺序重排（result.index 指向入参 documents 的下标）
            List<Document> ranked = new ArrayList<>(texts.size());
            for (int i = 0; i < results.size(); i++) {
                JSONObject r = results.getJSONObject(i);
                int idx = r.getIntValue("index");
                if (idx >= 0 && idx < candidates.size()) {
                    Document doc = candidates.get(idx);
                    doc.getMetadata().put("rerank_score", r.getDoubleValue("relevance_score"));
                    ranked.add(doc);
                }
            }
            log.info("[ToolRerank] 重排完成 | query={} | candidates={} | ranked={}",
                    query, candidates.size(), ranked.size());
            return ranked;
        } catch (Exception e) {
            log.error("[ToolRerank] 重排异常，返回原始候选 | query={}", query, e);
            return candidates;
        }
    }

    private Map<String, Object> buildRequestBody(String query, List<String> texts) {
        if (dashScopeProtocol) {
            return Map.of(
                    "model", model,
                    "input", Map.of("query", query, "documents", texts),
                    "parameters", Map.of("top_n", texts.size(), "return_documents", true)
            );
        }
        return Map.of(
                "model", model,
                "query", query,
                "documents", texts,
                "top_n", texts.size()
        );
    }

    private JSONArray extractResults(JSONObject root) {
        if (root == null) {
            return null;
        }
        if (dashScopeProtocol) {
            JSONObject output = root.getJSONObject("output");
            return output != null ? output.getJSONArray("results") : null;
        }
        return root.getJSONArray("results");
    }

    private static boolean isDashScopeProvider(ModelPoolRef ref) {
        return "qwen".equalsIgnoreCase(ref.provider()) || ref.endpoint().contains("dashscope");
    }

    private static String buildRerankUrl(String endpoint, boolean dashScopeProtocol) {
        if (dashScopeProtocol) {
            URI uri = URI.create(endpoint);
            return uri.getScheme() + "://" + uri.getHost() + DASHSCOPE_RERANK_PATH;
        }
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        return base + OPENROUTER_RERANK_PATH;
    }
}
