package com.travel.aiagent.common.config;

import org.springframework.core.env.Environment;

/**
 * 模型池引用解析结果：{@code {provider}.models.{modelKey}}。
 *
 * @param provider 提供商键（如 openrouter / deepseek / qwen）
 * @param modelKey 模型池中的键名
 * @param model    实际调用的模型 ID
 * @param apiKey   对应提供商的 API Key
 * @param endpoint 对应提供商的 Base URL
 */
public record ModelPoolRef(
        String provider,
        String modelKey,
        String model,
        String apiKey,
        String endpoint
) {

    private static final String MODELS_SEGMENT = ".models.";

    /**
     * 从 {@link Environment} 中按 {@code {provider}.models.{modelKey}} 格式解析模型配置。
     */
    public static ModelPoolRef resolve(Environment environment, String propertyName) {
        String ref = environment.getProperty(propertyName);
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException("模型引用配置缺失: " + propertyName);
        }

        int idx = ref.indexOf(MODELS_SEGMENT);
        if (idx <= 0) {
            throw new IllegalStateException(
                    "模型引用路径格式错误，应为 {provider}.models.{modelKey}，实际：" + ref);
        }

        String provider = ref.substring(0, idx);
        String modelKey = ref.substring(idx + MODELS_SEGMENT.length());

        String model = environment.getProperty(provider + MODELS_SEGMENT + modelKey);
        String apiKey = environment.getProperty(provider + ".api-key");
        String endpoint = environment.getProperty(provider + ".endpoint");

        if (model == null || apiKey == null || endpoint == null) {
            throw new IllegalStateException("模型配置缺失 | property=" + propertyName
                    + " | provider=" + provider
                    + " | modelKey=" + modelKey
                    + " | model存在=" + (model != null)
                    + " | apiKey存在=" + (apiKey != null)
                    + " | endpoint存在=" + (endpoint != null));
        }

        return new ModelPoolRef(provider, modelKey, model, apiKey, endpoint);
    }
}
