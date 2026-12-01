package com.travel.aiagent.common.core.rag;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.travel.aiagent.common.config.ModelPoolRef;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 多模态向量模型（跨模态检索的地基）。
 *
 * <p>把【页面图片】和【文本 query】编码进【同一个向量空间】——这样用户用文字提问，
 * 就能直接检索到相关的页面图片（方案 D 的核心）。
 *
 * <p>实现 Spring AI 的 {@link EmbeddingModel} 接口，因此可以直接喂给
 * {@code PgVectorStore}：add() 存图片向量、similaritySearch() 用文本查图片。
 *
 * <p>协议已升级为标准 OpenAI / OpenRouter 兼容 {@code POST {endpoint}/v1/embeddings}：
 * <ul>
 *   <li>文本向量：{@code {"model": "...", "input": "...", "dimensions": 1536}}</li>
 *   <li>图片向量：{@code {"model": "...", "input": [{"content": [{"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}]}], "dimensions": 1536}}</li>
 *   <li>以后若接回阿里百炼，也直接配置其 {@code compatible-mode} 端点走 OpenAI 兼容协议即可</li>
 * </ul>
 *
 * <p>配置（照 ChatClient / EmbeddingConfig 的模型池模式）：
 * <pre>
 *   pdf-rag.vision-embedding-model: openrouter.models.nemotron-embed
 * </pre>
 *
 * <p>⚠️ <b>刻意不注册成 Spring bean</b>（没有 @Component）：它 implements EmbeddingModel，
 * 一旦进容器，PgVectorStoreAutoConfiguration 注入 EmbeddingModel 时就会和
 * 主文本 embedding bean 产生歧义，启动直接失败。
 * 由 {@link PdfImageVectorStore} 手工 new 出来持有即可。
 */
@Slf4j
public class VisionEmbeddingModel implements EmbeddingModel {

    /** 图片 Document 的 metadata key：页面 PNG 的本地路径 */
    public static final String META_IMAGE_PATH = "imagePath";

    /** 单图大小上限（3MB），超了网关可能拒绝 */
    private static final int MAX_IMAGE_BYTES = 3 * 1024 * 1024;

    /**
     * 标准 OpenAI / OpenRouter / 兼容模式 Embeddings 接口路径。
     */
    private static final String DEFAULT_API_PATH = "/v1/embeddings";

    // 原 DashScope 原生多模态向量 API 路径（保留案发现场，已弃用原生协议，统一走 OpenAI 兼容端点）：
    // private static final String DEFAULT_API_PATH =
    //         "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding";

    private final String model;
    private final String apiKey;
    private final String apiUrl;
    private final int dimensions;
    private final RestClient restClient;

    public VisionEmbeddingModel(Environment environment) {
        ModelPoolRef ref = ModelPoolRef.resolve(environment, "pdf-rag.vision-embedding-model");
        this.model = ref.model();
        this.apiKey = ref.apiKey();
        this.dimensions = environment.getProperty("pdf-rag.vision-embedding-dimensions", Integer.class, 1536);

        String apiPath = environment.getProperty("pdf-rag.vision-embedding-path", DEFAULT_API_PATH);
        this.apiUrl = buildEmbeddingsUrl(ref.endpoint(), apiPath);
        this.restClient = RestClient.builder().build();

        // 原 DashScope 端点推导写法（保留案发现场：它会把 endpoint 的 /api 或 /compatible-mode 路径截断掉）：
        // URI uri = URI.create(endpoint);
        // this.apiUrl = uri.getScheme() + "://" + uri.getHost() + apiPath;

        log.info("[VisionEmbed] 初始化 | provider={} | model={} | dimensions={} | apiUrl={}",
                ref.provider(), model, dimensions, apiUrl);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> embeddings = new ArrayList<>();
        List<String> instructions = request.getInstructions();
        for (int i = 0; i < instructions.size(); i++) {
            embeddings.add(new Embedding(embedText(instructions.get(i)), i));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        Object imagePath = document.getMetadata().get(META_IMAGE_PATH);
        if (imagePath != null) {
            return embedImage(String.valueOf(imagePath));
        }
        return embedText(document.getText());
    }

    /**
     * 显式覆盖批量文档向量化：
     * {@code PgVectorStore.add()} 实际调用的是本方法而非 {@link #embed(Document)}；
     * {@link EmbeddingModel} 的默认实现会只提取 {@code doc.getText()} 走 {@link #call(EmbeddingRequest)}，
     * 导致 {@code META_IMAGE_PATH} 图片路径被旁路。这里按单条路由到 {@link #embed(Document)} 保证图片真正进视觉向量分支。
     */
    @Override
    public List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy batchingStrategy) {
        Assert.notNull(documents, "Documents must not be null");
        List<float[]> vectors = new ArrayList<>(documents.size());
        for (Document doc : documents) {
            vectors.add(embed(doc));
        }
        return vectors;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    String getApiUrl() {
        return apiUrl;
    }

    // ═══════════════════════════════════════════════════════════
    // 内部：文本 / 图片 → 向量
    // ═══════════════════════════════════════════════════════════

    /**
     * 文本 → 向量（OpenAI / OpenRouter 兼容格式）。
     */
    private float[] embedText(String text) {
        Map<String, Object> body = Map.of(
                "model", model,
                "input", text,
                "dimensions", dimensions
        );

        // 原 DashScope 原生请求体格式（保留案发现场）：
        // Map<String, Object> body = Map.of(
        //         "model", model,
        //         "input", Map.of("contents", List.of(Map.of("text", text))),
        //         "parameters", Map.of("dimension", dimensions)
        // );

        return doEmbed(body);
    }

    /**
     * 图片 → 向量（OpenRouter / OpenAI 兼容多模态格式：content + image_url data URI）。
     */
    private float[] embedImage(String imagePath) {
        try {
            byte[] png = Files.readAllBytes(Paths.get(imagePath));
            if (png.length > MAX_IMAGE_BYTES) {
                log.warn("[VisionEmbed] 图片超过 3MB 上限，接口可能拒绝 | imagePath={} | bytes={}",
                        imagePath, png.length);
            }
            String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);

            Map<String, Object> body = Map.of(
                    "model", model,
                    "input", List.of(Map.of(
                            "content", List.of(Map.of(
                                    "type", "image_url",
                                    "image_url", Map.of("url", dataUri)
                            ))
                    )),
                    "dimensions", dimensions
            );

            // 原 DashScope 原生图片请求体格式（保留案发现场）：
            // Map<String, Object> body = Map.of(
            //         "model", model,
            //         "input", Map.of("contents", List.of(Map.of("image", dataUri))),
            //         "parameters", Map.of("dimension", dimensions)
            // );

            return doEmbed(body);
        } catch (Exception e) {
            // 不再返回全 0 废向量污染 PGVector，交由上层 PdfIngestService / PdfRagChannel 的 fail-open 兜底
            throw new IllegalStateException("图片向量化失败 | imagePath=" + imagePath, e);
        }
    }

    protected float[] doEmbed(Map<String, Object> body) {
        String resp = postEmbeddings(body);
        JSONObject root = JSON.parseObject(resp);
        if (root == null) {
            throw new IllegalStateException("向量接口返回空响应 | model=" + model);
        }

        JSONArray data = root.getJSONArray("data");
        if (data == null || data.isEmpty()) {
            throw new IllegalStateException("向量接口响应缺少 data 字段 | model=" + model + " | resp=" + resp);
        }
        JSONArray vector = data.getJSONObject(0).getJSONArray("embedding");
        if (vector == null || vector.isEmpty()) {
            throw new IllegalStateException("向量接口响应缺少 embedding 数组 | model=" + model + " | resp=" + resp);
        }

        // 原 DashScope 原生响应解析格式（保留案发现场）：
        // JSONArray embeddings = root.getJSONObject("output").getJSONArray("embeddings");
        // JSONArray vector = embeddings.getJSONObject(0).getJSONArray("embedding");

        float[] result = new float[vector.size()];
        for (int i = 0; i < vector.size(); i++) {
            result[i] = vector.getFloatValue(i);
        }
        return result;
    }

    protected String postEmbeddings(Map<String, Object> body) {
        return restClient.post()
                .uri(apiUrl)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.toJSONString(body))
                .retrieve()
                .body(String.class);
    }

    static String buildEmbeddingsUrl(String endpoint, String apiPath) {
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        String path = apiPath.startsWith("/") ? apiPath : "/" + apiPath;
        if (base.endsWith("/v1") && path.startsWith("/v1/")) {
            path = path.substring("/v1".length());
        }
        return base + path;
    }
}
