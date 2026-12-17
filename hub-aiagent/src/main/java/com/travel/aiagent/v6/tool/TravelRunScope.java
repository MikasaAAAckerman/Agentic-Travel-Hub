package com.travel.aiagent.v6.tool;

import io.agentscope.core.agent.RuntimeContext;

/**
 * 通过 AgentScope {@link RuntimeContext} 显式透传的请求级身份与链路作用域，
 * 确保工具与 Hook 完全不依赖 {@link ThreadLocal}。
 */
public record TravelRunScope(
        String userId,
        String sessionId,
        Long chatId,
        String traceId
) {

    public TravelRunScope {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
    }

    public static TravelRunScope fromRuntimeContext(RuntimeContext context) {
        if (context == null) {
            throw new IllegalStateException("缺少服务端运行上下文 RuntimeContext");
        }
        TravelRunScope explicit = context.get(TravelRunScope.class);
        if (explicit != null) {
            return explicit;
        }
        String userId = context.getUserId();
        String sessionId = context.getSessionId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalStateException("缺少服务端身份 userId");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalStateException("缺少服务端身份 sessionId");
        }
        Long chatId = context.get("chatId", Long.class);
        String traceId = context.get("traceId", String.class);
        return new TravelRunScope(userId, sessionId, chatId, traceId);
    }
}
