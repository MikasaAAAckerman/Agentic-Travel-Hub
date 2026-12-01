package com.travel.aiagent.common.core.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("VisionEmbeddingModel（OpenAI 兼容多模态协议）单测")
class VisionEmbeddingModelTest {

    @Test
    @DisplayName("URL 拼接兼容 OpenRouter / 百炼 compatible-mode / 标准 /v1 端点")
    void buildsOpenAiCompatibleUrls() {
        assertThat(VisionEmbeddingModel.buildEmbeddingsUrl("https://openrouter.ai/api", "/v1/embeddings"))
                .isEqualTo("https://openrouter.ai/api/v1/embeddings");
        assertThat(VisionEmbeddingModel.buildEmbeddingsUrl("https://dashscope.aliyuncs.com/compatible-mode", "/v1/embeddings"))
                .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings");
        assertThat(VisionEmbeddingModel.buildEmbeddingsUrl("https://api.openai.com/v1/", "/v1/embeddings"))
                .isEqualTo("https://api.openai.com/v1/embeddings");
    }

    @Test
    @DisplayName("文本向量化使用标准 OpenAI 格式并解析 data[0].embedding")
    void embedsTextUsingOpenAiFormat() {
        StubVisionEmbeddingModel model = new StubVisionEmbeddingModel(mockEnv(),
                "{\"data\":[{\"embedding\":[0.25, -0.5, 0.75]}]}");

        float[] vec = model.embed("广州美食推荐");

        assertThat(vec).containsExactly(0.25f, -0.5f, 0.75f);
        assertThat(model.getApiUrl()).isEqualTo("https://openrouter.ai/api/v1/embeddings");
        assertThat(model.capturedBodies).hasSize(1);
        assertThat(model.capturedBodies.get(0))
                .containsEntry("model", "nvidia/nemotron-3.5-embed-8b:free")
                .containsEntry("input", "广州美食推荐")
                .containsEntry("dimensions", 1536);
    }

    @Test
    @DisplayName("批量 embed(List<Document>) 路由含 imagePath 的文档到图片 image_url 分支")
    @SuppressWarnings("unchecked")
    void batchEmbedRoutesImageDocumentsToMultimodalPayload(@TempDir Path tempDir) throws Exception {
        Path png = tempDir.resolve("page1.png");
        Files.write(png, new byte[]{1, 2, 3, 4});

        StubVisionEmbeddingModel model = new StubVisionEmbeddingModel(mockEnv(),
                "{\"data\":[{\"embedding\":[0.1, 0.2]}]}");

        Document imageDoc = new Document("page1", "第 1 页",
                Map.of(VisionEmbeddingModel.META_IMAGE_PATH, png.toString()));
        Document textDoc = new Document("chunk1", "纯文本分块", Map.of());

        List<float[]> vectors = model.embed(
                List.of(imageDoc, textDoc),
                EmbeddingOptions.builder().build(),
                docs -> List.of(docs));

        assertThat(vectors).hasSize(2);
        assertThat(model.capturedBodies).hasSize(2);

        // 第一条必须走多模态 content -> image_url data URI
        Object imageInput = model.capturedBodies.get(0).get("input");
        assertThat(imageInput).isInstanceOf(List.class);
        List<Map<String, Object>> inputList = (List<Map<String, Object>>) imageInput;
        List<Map<String, Object>> contentList = (List<Map<String, Object>>) inputList.get(0).get("content");
        Map<String, Object> part = contentList.get(0);
        assertThat(part).containsEntry("type", "image_url");
        Map<String, Object> imageUrl = (Map<String, Object>) part.get("image_url");
        assertThat((String) imageUrl.get("url")).startsWith("data:image/png;base64,");

        // 第二条无 imagePath，走普通文本
        assertThat(model.capturedBodies.get(1).get("input")).isEqualTo("纯文本分块");
    }

    @Test
    @DisplayName("响应异常时抛异常交由上层 fail-open，绝不返回全 0 废向量")
    void throwsOnInvalidResponseInsteadOfZeroVector() {
        StubVisionEmbeddingModel model = new StubVisionEmbeddingModel(mockEnv(),
                "{\"error\":{\"message\":\"unsupported input\"}}");

        assertThatThrownBy(() -> model.embed("test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少 data");
    }

    private static MockEnvironment mockEnv() {
        return new MockEnvironment()
                .withProperty("pdf-rag.vision-embedding-model", "openrouter.models.nemotron-embed")
                .withProperty("openrouter.api-key", "test-key")
                .withProperty("openrouter.endpoint", "https://openrouter.ai/api")
                .withProperty("openrouter.models.nemotron-embed", "nvidia/nemotron-3.5-embed-8b:free");
    }

    private static class StubVisionEmbeddingModel extends VisionEmbeddingModel {
        final List<Map<String, Object>> capturedBodies = new ArrayList<>();
        private final String stubResponse;

        StubVisionEmbeddingModel(MockEnvironment env, String stubResponse) {
            super(env);
            this.stubResponse = stubResponse;
        }

        @Override
        protected String postEmbeddings(Map<String, Object> body) {
            capturedBodies.add(body);
            return stubResponse;
        }
    }
}
