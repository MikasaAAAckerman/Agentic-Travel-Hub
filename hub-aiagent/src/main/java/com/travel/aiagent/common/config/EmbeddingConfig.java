package com.travel.aiagent.common.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

/**
 * 文本 Embedding 模型配置（OpenAI 兼容模式，复用模型池路由）。
 *
 * <p>当配置了 {@code agent-model.embedding} 时，手工构建 {@link OpenAiEmbeddingModel}
 * 并标注为 {@link Primary}，让 {@code PgVectorStore}、{@code LongTermMemory} 等直接走
 * OpenRouter / OpenAI 兼容 {@code /v1/embeddings} 接口。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "agent-model.embedding")
public class EmbeddingConfig {

    @Bean
    @Primary
    public EmbeddingModel embeddingModel(Environment environment) {
        ModelPoolRef ref = ModelPoolRef.resolve(environment, "agent-model.embedding");
        int dimensions = environment.getProperty("agent-model.embedding-dimensions", Integer.class, 1536);

        OpenAiApi openAiApi = OpenAiApi.builder()
                .baseUrl(ref.endpoint())
                .apiKey(ref.apiKey())
                .build();

        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(ref.model())
                .dimensions(dimensions)
                .build();

        log.info("[Config] Embedding 模型绑定 -> provider={} | modelKey={} | 实际模型名={} | dimensions={} | endpoint={}",
                ref.provider(), ref.modelKey(), ref.model(), dimensions, ref.endpoint());

        return new OpenAiEmbeddingModel(openAiApi, MetadataMode.EMBED, options);
    }
}
