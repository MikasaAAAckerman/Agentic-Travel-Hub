package com.travel.aiagent.v6.hook;

import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.utils.AgentMDC;
import com.travel.aiagent.v6.tool.TravelRunScope;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.ToolCallParam;
import org.slf4j.MDC;

import java.util.Map;

/**
 * 面向 v6 响应式与多线程执行场景的作用域化 SLF4J {@link MDC} 桥接器。
 *
 * <p>进入作用域时先抓取调用线程原有的 {@link MDC} 上下文快照，再通过 {@link AgentMDC} 写入
 * v6 链路与 Agent 字段，并在 {@link #close()} 时无条件恢复原快照，确保并发子专家或复用线程池绝不串台泄漏。
 */
public final class V6MdcScope implements AutoCloseable {

    private static final String ROOT_AGENT_NAME = "travel-harness-v6";
    private static final int CONTENT_MAX_LEN = 400;

    private final Map<String, String> previousContext;

    private V6MdcScope(Map<String, String> previousContext) {
        this.previousContext = previousContext;
    }

    /**
     * 基于 {@link ObservabilityRunState} 打开 MDC 作用域。
     */
    public static V6MdcScope open(ObservabilityRunState state, String agentName, String eventType) {
        if (state == null) {
            return open((TravelRunScope) null, agentName, null, null, eventType);
        }
        String resolvedAgent = nonBlankOrDefault(agentName, ROOT_AGENT_NAME);
        String subAgent = isRoot(resolvedAgent) ? null : resolvedAgent;
        return open(state.scope(), resolvedAgent, subAgent, state.reasoningRounds(), eventType);
    }

    /**
     * 基于 {@link TravelRunScope} 与显式执行元数据打开 MDC 作用域。
     */
    public static V6MdcScope open(TravelRunScope scope,
                                  String agentName,
                                  String subAgentName,
                                  Integer round,
                                  String eventType) {
        if (scope == null) {
            return open(null, null, null, null, agentName, subAgentName, round, eventType);
        }
        return open(scope.traceId(), scope.userId(), scope.sessionId(), scope.chatId(),
                agentName, subAgentName, round, eventType);
    }

    /**
     * 基于原始链路与会话标识打开 MDC 作用域。
     */
    public static V6MdcScope open(String traceId,
                                  String userId,
                                  String sessionId,
                                  Long chatId,
                                  String agentName,
                                  String subAgentName,
                                  Integer round,
                                  String eventType) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        V6MdcScope mdcScope = new V6MdcScope(previous);
        AgentMDC.clear();
        AgentMDC.clearContentContext();

        if (hasText(traceId)) {
            AgentMDC.setTraceId(traceId.trim());
        }
        if (hasText(userId)) {
            AgentMDC.setUserId(userId.trim());
        }
        if (hasText(sessionId)) {
            AgentMDC.setSessionId(sessionId.trim());
        }
        if (chatId != null) {
            AgentMDC.setChatId(String.valueOf(chatId));
        }
        if (hasText(agentName)) {
            AgentMDC.setAgentName(agentName.trim());
        }
        if (hasText(subAgentName)) {
            AgentMDC.setSubAgentName(subAgentName.trim());
        }
        if (round != null) {
            AgentMDC.setRound(round);
        }
        AgentMDC.setIsRetry(false);
        if (hasText(eventType)) {
            AgentMDC.setEventType(eventType.trim());
        }
        return mdcScope;
    }

    /**
     * 为异步工具线程中的 {@code hub-tools} 执行打开 MDC 作用域：
     * 从 AgentScope {@link ToolCallParam#getRuntimeContext()} 解析上下文，缺省时 fail-open 安全降级。
     */
    public static V6MdcScope openForTool(ToolCallParam param, String toolName) {
        return openForTool(param != null ? param.getRuntimeContext() : null,
                param != null ? param.getAgent() : null, toolName);
    }

    /** 原生工具由框架直接注入运行上下文和实际调用专家，与桥接工具共用相同的轮次解析及恢复逻辑。 */
    public static V6MdcScope openForTool(RuntimeContext runtimeContext, Agent agent, String toolName) {
        TravelRunScope scope = resolveScopeSafely(runtimeContext);
        ObservabilityRunState runState = runtimeContext != null
                ? runtimeContext.get(ObservabilityRunState.class)
                : null;
        if (scope == null && runState != null) {
            scope = runState.scope();
        }
        String agentName = agent != null && hasText(agent.getName()) ? agent.getName().trim() : ROOT_AGENT_NAME;
        boolean root = isRoot(agentName);
        String subAgentName = root ? null : agentName;
        Integer round = null;
        if (runState != null) {
            round = root ? runState.reasoningRounds() : runState.resolveSubagentRound(agent);
        }
        V6MdcScope mdcScope = open(scope, agentName, subAgentName, round, AgentEventType.TOOL_CALL.getType());
        if (hasText(toolName)) {
            setToolNames(toolName);
        }
        return mdcScope;
    }

    public static void setRound(int round) {
        AgentMDC.setRound(round);
    }

    public static void setSubAgentName(String subAgentName) {
        if (hasText(subAgentName)) {
            AgentMDC.setSubAgentName(subAgentName.trim());
        }
    }

    public static void setEventType(String eventType) {
        if (hasText(eventType)) {
            AgentMDC.setEventType(eventType.trim());
        }
    }

    public static void setPlannerInput(String input) {
        if (hasText(input)) {
            AgentMDC.setPlannerInput(sanitizeForJsonLog(input));
        }
    }

    public static void setPlannerOutput(String output) {
        if (hasText(output)) {
            AgentMDC.setPlannerOutput(sanitizeForJsonLog(output));
        }
    }

    public static void setPlannerAction(String action) {
        if (hasText(action)) {
            AgentMDC.setPlannerAction(sanitizeForJsonLog(action));
        }
    }

    public static void setWorkerConclusion(String conclusion) {
        if (hasText(conclusion)) {
            AgentMDC.setWorkerConclusion(sanitizeForJsonLog(conclusion));
        }
    }

    public static void setToolNames(String toolNames) {
        if (hasText(toolNames)) {
            AgentMDC.setToolNames(sanitizeForJsonLog(toolNames));
        }
    }

    @Override
    public void close() {
        if (previousContext == null || previousContext.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(previousContext);
        }
    }

    private static TravelRunScope resolveScopeSafely(RuntimeContext context) {
        if (context == null) {
            return null;
        }
        try {
            return TravelRunScope.fromRuntimeContext(context);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static String sanitizeForJsonLog(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String collapsed = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        String clipped = collapsed.length() > CONTENT_MAX_LEN
                ? collapsed.substring(0, CONTENT_MAX_LEN) + "...(" + collapsed.length() + " chars)"
                : collapsed;
        return clipped.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean isRoot(String agentName) {
        return ROOT_AGENT_NAME.equals(agentName);
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return hasText(value) ? value.trim() : fallback;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
