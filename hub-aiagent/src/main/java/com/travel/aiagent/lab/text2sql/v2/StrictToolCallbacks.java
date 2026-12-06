package com.travel.aiagent.lab.text2sql.v2;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 公共的声明式 {@code @Tool} 安全装饰器工厂。
 *
 * <p>解决 v1 把 {@code FunctionToolCallback} 样板代码写死在业务类里的问题：
 * 业务侧只需用纯正的 Spring AI {@code @Tool} + {@code @ToolParam} 在大类里自由拆分方法；
 * 注册时统一调用 {@link #from(Object)}，自动读取每个 {@code @Tool} 自身的 {@code inputSchema}
 * 提取合法顶层字段白名单，拦截 Spring AI 底层静默丢弃未知 JSON 键的行为。
 */
@Slf4j
public final class StrictToolCallbacks {

    private StrictToolCallbacks() {
    }

    public static ToolCallback[] from(Object... toolBeans) {
        ToolCallback[] raw = ToolCallbacks.from(toolBeans);
        ToolCallback[] wrapped = new ToolCallback[raw.length];
        for (int i = 0; i < raw.length; i++) {
            wrapped[i] = wrap(raw[i]);
        }
        return wrapped;
    }

    public static ToolCallback wrap(ToolCallback delegate) {
        Set<String> allowedKeys = extractTopLevelProperties(delegate.getToolDefinition().inputSchema());
        return new StrictTopLevelKeyCallback(delegate, allowedKeys);
    }

    static Set<String> extractTopLevelProperties(String inputSchemaJson) {
        if (inputSchemaJson == null || inputSchemaJson.isBlank()) {
            return Collections.emptySet();
        }
        JSONObject schema = JSON.parseObject(inputSchemaJson);
        if (schema == null) {
            return Collections.emptySet();
        }
        JSONObject props = schema.getJSONObject("properties");
        if (props == null || props.isEmpty()) {
            return Collections.emptySet();
        }
        return Set.copyOf(props.keySet());
    }

    private static final class StrictTopLevelKeyCallback implements ToolCallback {

        private final ToolCallback delegate;
        private final Set<String> allowedKeys;

        private StrictTopLevelKeyCallback(ToolCallback delegate, Set<String> allowedKeys) {
            this.delegate = delegate;
            this.allowedKeys = allowedKeys;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            String err = validateKeys(toolInput);
            return err != null ? JSON.toJSONString(err) : delegate.call(toolInput);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            log.info("Tool: {} 开始被调用，入参为 -> {}", delegate.getToolDefinition().name(), toolInput);
            String err = validateKeys(toolInput);
            return err != null ? JSON.toJSONString(err) : delegate.call(toolInput, toolContext);
        }

        private String validateKeys(String toolInput) {
            if (toolInput == null || toolInput.isBlank()) {
                return null;
            }
            JSONObject obj;
            try {
                obj = JSON.parseObject(toolInput);
            } catch (Exception e) {
                return "ERROR_INVALID_JSON: 工具入参 JSON 解析失败：" + e.getMessage();
            }
            if (obj == null || obj.isEmpty()) {
                return null;
            }
            List<String> unknown = obj.keySet().stream()
                    .filter(k -> !allowedKeys.contains(k))
                    .sorted()
                    .toList();
            if (!unknown.isEmpty()) {
                String toolName = delegate.getToolDefinition().name();
                log.warn("[Lab-v2] 拦截工具未知参数 | tool={} | unknown={} | allowed={}", toolName, unknown, allowedKeys);
                return "ERROR_UNSUPPORTED_PARAM: 工具 [" + toolName + "] 不支持顶层参数 " + unknown
                        + "，仅允许 " + allowedKeys + "。请严格按参数契约重试或明确告知用户不支持。";
            }
            return null;
        }
    }
}
