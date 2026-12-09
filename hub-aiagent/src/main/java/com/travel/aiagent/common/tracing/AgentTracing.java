package com.travel.aiagent.common.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import lombok.Getter;
import org.springframework.stereotype.Component;

/**
 * Agent 分布式追踪组件
 *
 * <p>基于 Micrometer Tracing（桥接 OpenTelemetry）的 {@link Tracer#withSpan(Span)} 绑定线程上下文：
 * 不再使用全局 {@code AtomicReference<Span>} 手动缓存父 Span（避免跨线程覆盖和结束后未清理导致的错挂父节点），
 * 同时也让 Spring AI / PgVector / JDBC 等内置自动埋点能自动挂入当前活跃 Span 下面。
 */
@Component
@Getter
public class AgentTracing {

    private final Tracer tracer;

    public AgentTracing(Tracer tracer) {
        this.tracer = tracer;
    }

    /** 创建 Agent 级别 Span（调用方需配合 {@link #openScope(Span)} 使用 try-with-resources） */
    public Span createAgentSpan(String agentName) {
        return tracer.nextSpan()
                .name("Agent." + agentName)
                .tag("agent.name", agentName)
                .tag("span.type", "agent")
                .start();
    }

    /** 创建 Planner 级别 Span（无归属 Agent 名称时的兼容入口） */
    public Span createPlannerSpan(String methodName) {
        return createPlannerSpan(methodName, null);
    }

    /** 创建 Planner 级别 Span，带上归属 Agent 名称以便 Jaeger 直观区分 */
    public Span createPlannerSpan(String methodName, String ownerAgentName) {
        String spanName = (ownerAgentName != null && !ownerAgentName.isBlank())
                ? "Planner." + ownerAgentName + "." + methodName
                : "Planner." + methodName;
        Span span = tracer.nextSpan()
                .name(spanName)
                .tag("planner.method", methodName)
                .tag("span.type", "planner");
        if (ownerAgentName != null && !ownerAgentName.isBlank()) {
            span.tag("agent.name", ownerAgentName);
        }
        return span.start();
    }

    /** 创建 Worker 级别 Span（无归属 Agent 名称时的兼容入口） */
    public Span createWorkerSpan(String methodName) {
        return createWorkerSpan(methodName, null);
    }

    /** 创建 Worker 级别 Span，带上归属 Agent 名称以便 Jaeger 直观区分 */
    public Span createWorkerSpan(String methodName, String ownerAgentName) {
        String spanName = (ownerAgentName != null && !ownerAgentName.isBlank())
                ? "Worker." + ownerAgentName + "." + methodName
                : "Worker." + methodName;
        Span span = tracer.nextSpan()
                .name(spanName)
                .tag("worker.method", methodName)
                .tag("span.type", "worker");
        if (ownerAgentName != null && !ownerAgentName.isBlank()) {
            span.tag("agent.name", ownerAgentName);
        }
        return span.start();
    }

    /** 创建工具调用级别 Span */
    public Span createToolSpan(String toolName) {
        return tracer.nextSpan()
                .name("Tool." + toolName)
                .tag("tool.name", toolName)
                .tag("span.type", "tool")
                .start();
    }

    /** 将 Span 绑定到当前线程作用域；离开 try 块自动恢复父 Span */
    public Tracer.SpanInScope openScope(Span span) {
        return span != null ? tracer.withSpan(span) : () -> { };
    }

    /** 结束 Span 并记录结果 */
    public void endSpan(Span span, boolean success) {
        if (span != null) {
            span.tag("success", String.valueOf(success));
            span.end();
        }
    }

    /** 结束 Span 并记录异常 */
    public void endSpanWithError(Span span, Throwable t) {
        if (span != null) {
            span.tag("success", "false");
            span.tag("error.type", t.getClass().getSimpleName());
            span.tag("error.message", t.getMessage() != null
                    ? t.getMessage().substring(0, Math.min(100, t.getMessage().length()))
                    : "unknown");
            span.error(t);
            span.end();
        }
    }

    /** 获取当前 TraceId（用于日志关联） */
    public String getCurrentTraceId() {
        Span span = tracer.currentSpan();
        if (span != null) {
            TraceContext context = span.context();
            return context.traceId();
        }
        return null;
    }
}
