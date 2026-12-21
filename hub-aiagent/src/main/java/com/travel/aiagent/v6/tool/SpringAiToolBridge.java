package com.travel.aiagent.v6.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.v6.grounding.EvidenceRegistry;
import com.travel.aiagent.v6.grounding.ToolArgumentGuard;
import com.travel.aiagent.v6.hook.V6MdcScope;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.springframework.aop.support.AopUtils;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.AnnotatedElementUtils;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 将现有的 Spring AI {@code @Tool} Bean（如 {@code hub-tools} 模块下的工具类）
 * 桥接为 AgentScope {@link AgentTool} 实例，使 v6 子专家无需重复实现即可直接复用全套领域能力。
 */
public final class SpringAiToolBridge {

    private static final ParameterNameDiscoverer PARAMETER_NAME_DISCOVERER = new DefaultParameterNameDiscoverer();

    private final ObjectMapper objectMapper;

    public SpringAiToolBridge(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /**
     * 将 {@code bean} 上所有标注了 Spring AI {@code @Tool} 的方法注册到 {@code toolkit}。
     */
    public void registerBean(Toolkit toolkit, Object bean) {
        registerBean(toolkit, bean, null);
    }

    /**
     * 将 {@code bean} 上解析名称命中 {@code allowedToolNames} 的 Spring AI {@code @Tool} 方法注册到
     * {@code toolkit}（当白名单为 null 或空时注册全部方法）。
     */
    public void registerBean(Toolkit toolkit, Object bean, Set<String> allowedToolNames) {
        if (toolkit == null || bean == null) {
            return;
        }
        for (AgentTool tool : adaptBean(bean, allowedToolNames)) {
            toolkit.registerAgentTool(tool);
        }
    }

    public List<AgentTool> adaptBean(Object bean, Set<String> allowedToolNames) {
        if (bean == null) {
            return List.of();
        }
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        List<AgentTool> adapted = new ArrayList<>();
        for (Method method : targetClass.getMethods()) {
            Tool toolAnnotation = AnnotatedElementUtils.findMergedAnnotation(method, Tool.class);
            if (toolAnnotation == null) {
                continue;
            }
            String toolName = toolAnnotation.name() != null && !toolAnnotation.name().isBlank()
                    ? toolAnnotation.name().trim()
                    : method.getName();
            if (allowedToolNames != null && !allowedToolNames.isEmpty() && !allowedToolNames.contains(toolName)) {
                continue;
            }
            adapted.add(buildAgentTool(bean, method, toolName, toolAnnotation.description()));
        }
        return adapted;
    }

    private AgentTool buildAgentTool(Object bean, Method method, String toolName, String description) {
        method.setAccessible(true);
        Parameter[] parameters = method.getParameters();
        String[] paramNames = resolveParameterNames(method, parameters);
        Map<String, Object> schema = buildParameterSchema(parameters, paramNames);
        String resolvedDescription = (description == null || description.isBlank()) ? toolName : description;

        return new AgentTool() {
            @Override
            public String getName() {
                return toolName;
            }

            @Override
            public String getDescription() {
                return resolvedDescription;
            }

            @Override
            public Map<String, Object> getParameters() {
                return schema;
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.fromCallable(() -> {
                            try (V6MdcScope ignored = V6MdcScope.openForTool(param, toolName)) {
                                return invokeTool(bean, method, parameters, paramNames, param, toolName);
                            }
                        })
                        .subscribeOn(Schedulers.boundedElastic());
            }
        };
    }

    private ToolResultBlock invokeTool(Object bean,
                                       Method method,
                                       Parameter[] parameters,
                                       String[] paramNames,
                                       ToolCallParam param, String toolName) {
        Map<String, Object> input = param != null && param.getInput() != null
                ? param.getInput()
                : Map.of();
        Object[] args = new Object[parameters.length];
        try {
            String violation = ToolArgumentGuard.violation(toolName, input, param == null ? null : param.getRuntimeContext());
            if (violation != null) return ToolResultBlock.error("INVALID_ARGUMENT " + violation + "，请修正后重试");
            for (int i = 0; i < parameters.length; i++) {
                Parameter parameter = parameters[i];
                Object rawValue = input.get(paramNames[i]);
                args[i] = convertArgument(rawValue, parameter.getType());
            }
            Object result = method.invoke(bean, args);
            String text = result == null ? "" : String.valueOf(result);
            if (text.startsWith("搜索失败，未能获取到结果")) return ToolResultBlock.error(text);
            return ToolResultBlock.text(EvidenceRegistry.attach(param == null ? null : param.getRuntimeContext(),
                    toolName, EvidenceRegistry.Kind.TOOL_OUTPUT, result, text));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException() != null ? e.getTargetException() : e;
            return ToolResultBlock.error("工具执行异常(" + method.getName() + "): " + cause.getMessage());
        } catch (Exception e) {
            return ToolResultBlock.error("工具调用失败(" + method.getName() + "): " + e.getMessage());
        }
    }

    private static String[] resolveParameterNames(Method method, Parameter[] parameters) {
        String[] discovered = PARAMETER_NAME_DISCOVERER.getParameterNames(method);
        String[] names = new String[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            String candidate = (discovered != null && i < discovered.length) ? discovered[i] : null;
            names[i] = (candidate != null && !candidate.isBlank()) ? candidate : parameters[i].getName();
        }
        return names;
    }

    private Object convertArgument(Object rawValue, Class<?> targetType) {
        if (rawValue == null) {
            return defaultPrimitiveValue(targetType);
        }
        if (targetType.isInstance(rawValue)) {
            return rawValue;
        }
        if (targetType == String.class) {
            return String.valueOf(rawValue);
        }
        return objectMapper.convertValue(rawValue, targetType);
    }

    private static Object defaultPrimitiveValue(Class<?> targetType) {
        if (!targetType.isPrimitive()) {
            return null;
        }
        if (targetType == int.class) {
            return 0;
        }
        if (targetType == long.class) {
            return 0L;
        }
        if (targetType == double.class) {
            return 0.0d;
        }
        if (targetType == float.class) {
            return 0.0f;
        }
        if (targetType == boolean.class) {
            return false;
        }
        return null;
    }

    private static Map<String, Object> buildParameterSchema(Parameter[] parameters, String[] paramNames) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            ToolParam toolParam = AnnotatedElementUtils.findMergedAnnotation(parameter, ToolParam.class);
            Map<String, Object> prop = schemaForType(parameter.getType());
            if (toolParam != null && toolParam.description() != null && !toolParam.description().isBlank()) {
                prop.put("description", toolParam.description());
            }
            String name = paramNames[i];
            properties.put(name, prop);
            boolean isRequired = toolParam == null || toolParam.required();
            if (isRequired) {
                required.add(name);
            }
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("properties", properties);
        if (!required.isEmpty()) {
            root.put("required", required);
        }
        root.put("additionalProperties", false);
        return root;
    }

    private static Map<String, Object> schemaForType(Class<?> type) {
        Map<String, Object> schema = new LinkedHashMap<>();
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class) {
            schema.put("type", "integer");
        } else if (type == double.class || type == Double.class || type == float.class || type == Float.class) {
            schema.put("type", "number");
        } else if (type == boolean.class || type == Boolean.class) {
            schema.put("type", "boolean");
        } else if (Collection.class.isAssignableFrom(type) || type.isArray()) {
            schema.put("type", "array");
            schema.put("items", Map.of("type", "string"));
        } else if (Map.class.isAssignableFrom(type)) {
            schema.put("type", "object");
        } else {
            schema.put("type", "string");
        }
        return schema;
    }
}
