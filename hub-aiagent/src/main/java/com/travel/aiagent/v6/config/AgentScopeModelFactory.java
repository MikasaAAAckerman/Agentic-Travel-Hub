package com.travel.aiagent.v6.config;

import com.travel.aiagent.common.config.ModelPoolRef;
import io.agentscope.core.formatter.Formatter;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Resolves and caches AgentScope {@link OpenAIChatModel} instances for v6 from the
 * existing {@code agent-model.*} pool (preferring {@code agent-model.v6}, then
 * {@code agent-model.planner}), with fallback to {@code agentscope.v6.*} or
 * {@code spring.ai.openai.*}.
 */
@Slf4j
@Component
public class AgentScopeModelFactory {

    private final Environment environment;
    private volatile OpenAIChatModel streamingModel;
    private volatile OpenAIChatModel blockingModel;

    public AgentScopeModelFactory(Environment environment) {
        this.environment = environment;
    }

    public OpenAIChatModel streaming() {
        return getOrCreate(true);
    }

    public OpenAIChatModel blocking() {
        return getOrCreate(false);
    }

    public ModelPoolRef resolveModelRef() {
        if (hasText(environment.getProperty("agent-model.v6"))) {
            return ModelPoolRef.resolve(environment, "agent-model.v6");
        }
        if (hasText(environment.getProperty("agent-model.planner"))) {
            return ModelPoolRef.resolve(environment, "agent-model.planner");
        }
        String directKey = environment.getProperty("agentscope.v6.api-key");
        String directEndpoint = environment.getProperty("agentscope.v6.base-url");
        String directModel = environment.getProperty("agentscope.v6.model");
        if (hasText(directKey) && hasText(directEndpoint) && hasText(directModel)) {
            return new ModelPoolRef("agentscope-v6", directModel, directModel, directKey, directEndpoint);
        }

        String openAiKey = environment.getProperty("spring.ai.openai.api-key");
        String openAiEndpoint = environment.getProperty("spring.ai.openai.base-url");
        String openAiModel = environment.getProperty("spring.ai.openai.chat.options.model");
        if (hasText(openAiKey) && hasText(openAiEndpoint) && hasText(openAiModel)) {
            return new ModelPoolRef("openai", openAiModel, openAiModel, openAiKey, openAiEndpoint);
        }

        throw new IllegalStateException(
                "未找到 v6 模型配置，请配置 agent-model.v6 / agent-model.planner / spring.ai.openai.*");
    }

    private OpenAIChatModel getOrCreate(boolean stream) {
        OpenAIChatModel cached = stream ? streamingModel : blockingModel;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            cached = stream ? streamingModel : blockingModel;
            if (cached != null) {
                return cached;
            }
            ModelPoolRef ref = resolveModelRef();
            boolean deepSeek = isDeepSeek(ref.endpoint(), ref.model());
            Formatter<OpenAIMessage, OpenAIResponse, OpenAIRequest> formatter =
                    deepSeek ? new DeepSeekFormatter() : new OpenAIChatFormatter();

            log.info("[V6-Model] 构建 AgentScope OpenAIChatModel | stream={} | provider={} | model={} | deepSeek={}",
                    stream, ref.provider(), ref.model(), deepSeek);

            OpenAIChatModel created = OpenAIChatModel.builder()
                    .apiKey(ref.apiKey())
                    .modelName(ref.model())
                    .baseUrl(normalizeBaseUrl(ref.endpoint()))
                    .stream(stream)
                    .formatter(formatter)
                    .nativeStructuredOutput(!deepSeek)
                    .build();

            if (stream) {
                streamingModel = created;
            } else {
                blockingModel = created;
            }
            return created;
        }
    }

    static boolean isDeepSeek(String endpoint, String model) {
        String lowerEndpoint = endpoint == null ? "" : endpoint.toLowerCase(Locale.ROOT);
        String lowerModel = model == null ? "" : model.toLowerCase(Locale.ROOT);
        return lowerEndpoint.contains("deepseek") || lowerModel.contains("deepseek");
    }

    private static String normalizeBaseUrl(String endpoint) {
        if (endpoint == null) {
            return null;
        }
        String trimmed = endpoint.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
