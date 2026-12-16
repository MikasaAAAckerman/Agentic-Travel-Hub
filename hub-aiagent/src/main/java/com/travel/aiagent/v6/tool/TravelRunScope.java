package com.travel.aiagent.v6.tool;

import io.agentscope.core.agent.RuntimeContext;

/**
 * Explicit per-request identity and tracing scope carried via AgentScope {@link RuntimeContext}
 * so tools and hooks never depend on {@link ThreadLocal}.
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
