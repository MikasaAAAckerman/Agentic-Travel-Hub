package com.travel.aiagent.v6.hook;

import com.travel.aiagent.common.core.rag.ToolRagChannel;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.rag.Query;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 只挂载到每次委派新建、独占 Toolkit 的子专家。一次委派只检索一次，后续 ReAct 轮次沿用结果。 */
@Slf4j
public record ToolRagHook(ToolRagChannel channel, Set<String> pinned, int topK, Duration timeout) implements Hook {
    public ToolRagHook {
        pinned = Set.copyOf(pinned);
        if (topK < 1 || !timeout.isPositive()) throw new IllegalArgumentException("Tool RAG 的 topK 和超时必须为正");
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        if (!(event instanceof PreCallEvent call)) return Mono.just(event);
        var toolkit = call.getAgent().getToolkit();
        var eligible = new HashSet<>(toolkit.getToolNames());
        eligible.removeAll(pinned);
        if (eligible.size() <= topK) return Mono.just(event);

        String task = call.getInputMessages().reversed().stream().filter(m -> m.getRole() == MsgRole.USER)
                .map(Msg::getTextContent).filter(text -> text != null && !text.isBlank()).findFirst().orElse("");
        if (task.isEmpty()) return Mono.just(event);

        return Mono.deferContextual(ctx -> {
            RuntimeContext runtime = ctx.getOrDefault(ObservabilityHook.RUNTIME_CONTEXT_KEY, null);
            String trace = runtime == null ? null : runtime.get("traceId", String.class);
            String agent = call.getAgent().getName();
            int before = toolkit.getToolNames().size();
            long start = System.nanoTime();
            // 检索线程只计算候选。取消或超时后即使底层 HTTP 迟到，也不能再修改专家工具包。
            return Mono.fromCallable(() -> select(task, Set.copyOf(eligible)))
                    .subscribeOn(Schedulers.boundedElastic()).timeout(timeout)
                    .onErrorResume(error -> {
                        log.warn("[V6-ToolRag] 检索失败，保留原工具集 | traceId={} | agent={} | cause={}",
                                trace, agent, error.getClass().getSimpleName());
                        return Mono.just(List.of());
                    }).map(selected -> {
                        if (!selected.isEmpty()) {
                            eligible.removeAll(selected);
                            eligible.forEach(toolkit::removeTool);
                        }
                        log.info("[V6-ToolRag] {} | traceId={} | agent={} | schemas={} -> {} | selected={} | elapsedMs={}",
                                selected.isEmpty() ? "无有效候选，保留原工具集" : "按委派任务裁剪", trace, agent,
                                before, toolkit.getToolNames().size(), selected, (System.nanoTime() - start) / 1_000_000);
                        return event;
                    });
        });
    }

    private List<String> select(String task, Set<String> eligible) {
        return channel.retrieveCandidates(new Query(task), eligible).stream()
                .map(ToolRagChannel::toolName).filter(eligible::contains).distinct().limit(topK).toList();
    }
}
