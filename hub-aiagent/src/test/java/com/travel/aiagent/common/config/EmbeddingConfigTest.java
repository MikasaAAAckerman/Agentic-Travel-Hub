package com.travel.aiagent.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ModelPoolRef} 与 {@link EmbeddingConfig} 单元测试。
 */
class EmbeddingConfigTest {

    @Test
    void resolvesModelPoolAndCreatesOpenAiEmbeddingModel() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("agent-model.embedding", "openrouter.models.nemotron-embed")
                .withProperty("agent-model.embedding-dimensions", "1536")
                .withProperty("openrouter.api-key", "test-key")
                .withProperty("openrouter.endpoint", "https://openrouter.ai/api")
                .withProperty("openrouter.models.nemotron-embed", "nvidia/nemotron-3.5-embed-8b:free");

        ModelPoolRef ref = ModelPoolRef.resolve(env, "agent-model.embedding");
        assertEquals("openrouter", ref.provider());
        assertEquals("nemotron-embed", ref.modelKey());
        assertEquals("nvidia/nemotron-3.5-embed-8b:free", ref.model());

        EmbeddingModel model = new EmbeddingConfig().embeddingModel(env);
        assertInstanceOf(OpenAiEmbeddingModel.class, model);
    }

    @Test
    void throwsClearErrorOnInvalidRefFormat() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("agent-model.embedding", "invalid-ref");

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> ModelPoolRef.resolve(env, "agent-model.embedding"));
        assertTrue(ex.getMessage().contains("{provider}.models.{modelKey}"));
    }
}
