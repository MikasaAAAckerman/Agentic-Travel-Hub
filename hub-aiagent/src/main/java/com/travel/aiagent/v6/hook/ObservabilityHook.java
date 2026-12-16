package com.travel.aiagent.v6.hook;

import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.v6.tool.TravelRunScope;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.ErrorEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.hook.PreActingEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.hook.PreReasoningEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.tool.AgentTool;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Unified AgentScope {@link Hook} for v6 observability, structured SSE execution-tree
 * events, travel task mutation tracking, and cooperative cancellation — with zero {@code ThreadLocal}.
 */
@Slf4j
public class ObservabilityHook implements Hook {

    /** Key used by AgentScope {@code AgentBase} to store {@link RuntimeContext} in Reactor Context. */
    static final String RUNTIME_CONTEXT_KEY = "io.agentscope.core.agent.AgentBase.runtimeContext";

    private static final String ROOT_AGENT_NAME = "travel-harness-v6";

    private static final Set<String> ORCHESTRATOR_DISPATCH_TOOLS = Set.of(
            "agent_spawn",
            "agent_send"
    );

    private static final Set<String> ORCHESTRATOR_CONTROL_TOOLS = Set.of(
            "agent_spawn",
            "agent_send",
            "agent_stop",
            "wait_async_results"
    );

    private static final Set<String> TASK_MUTATION_TOOLS = Set.of(
            "replacePendingTasks",
            "updateTravelTaskStatus",
            "deleteTravelTask"
    );

    private final Tracer tracer;
    private final AgentMetrics agentMetrics;
    private final ObservabilityRunState fallbackState;
    private final Predicate<String> cancellationChecker;

    public ObservabilityHook(Tracer tracer, AgentMetrics agentMetrics) {
        this(tracer, agentMetrics, null, null);
    }

    public ObservabilityHook(Tracer tracer,
                             AgentMetrics agentMetrics,
                             Predicate<String> cancellationChecker) {
        this(tracer, agentMetrics, null, cancellationChecker);
    }

    public ObservabilityHook(Tracer tracer,
                             AgentMetrics agentMetrics,
                             ObservabilityRunState fallbackState,
                             Predicate<String> cancellationChecker) {
        this.tracer = tracer != null ? tracer : Tracer.NOOP;
        this.agentMetrics = agentMetrics;
        this.fallbackState = fallbackState;
        this.cancellationChecker = cancellationChecker;
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        return Mono.deferContextual(ctxView -> {
            ObservabilityRunState state = resolveState(ctxView);
            if (state != null) {
                handleEvent(event, state);
            }
            return Mono.just(event);
        });
    }

    private ObservabilityRunState resolveState(ContextView ctxView) {
        if (ctxView != null && ctxView.hasKey(RUNTIME_CONTEXT_KEY)) {
            RuntimeContext runtimeContext = ctxView.get(RUNTIME_CONTEXT_KEY);
            if (runtimeContext != null) {
                ObservabilityRunState fromRuntime = runtimeContext.get(ObservabilityRunState.class);
                if (fromRuntime != null) {
                    return fromRuntime;
                }
            }
        }
        return fallbackState;
    }

    @SuppressWarnings("deprecation")
    private void handleEvent(HookEvent event, ObservabilityRunState state) {
        switch (event) {
            case PreCallEvent preCall -> onPreCall(preCall, state);
            case PreReasoningEvent preReasoning -> onPreReasoning(preReasoning, state);
            case PostReasoningEvent postReasoning -> onPostReasoning(postReasoning, state);
            case PreActingEvent preActing -> onPreActing(preActing, state);
            case PostActingEvent postActing -> onPostActing(postActing, state);
            case PostCallEvent postCall -> onPostCall(postCall, state);
            case ErrorEvent errorEvent -> onError(errorEvent, state);
            default -> {
                // Chunk / summary events are handled directly by HarnessTravelEngine flux.
            }
        }
    }

    private void onPreCall(PreCallEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        TravelRunScope scope = state.scope();
        if (!isRootAgent(agentName)) {
            Span parent = state.rootSpan();
            Span subagentSpan = (parent != null ? tracer.nextSpan(parent) : tracer.nextSpan())
                    .name("Subagent." + agentName)
                    .tag("subagent.name", agentName)
                    .tag("trace.id", safe(scope.traceId()))
                    .tag("user.id", safe(scope.userId()))
                    .tag("session.id", safe(scope.sessionId()));

            String runId = state.startSubagentRun(
                    agentInstanceKey(event), agentName, subagentSpan.start(), System.nanoTime());
            String taskSummary = extractTaskSummary(event.getInputMessages());
            state.emitEvent(V6ProgressEvent.subagentStart(runId, agentName, taskSummary));
            log.info("[V6-Hook] Subagent PreCall | subagent={} | runId={} | traceId={}",
                    agentName, runId, scope.traceId());
            return;
        }

        state.markCallStarted(System.nanoTime());

        Span rootSpan = tracer.nextSpan()
                .name("Agent." + agentName)
                .tag("agent.name", agentName)
                .tag("agent.engine", "agentscope-harness")
                .tag("trace.id", safe(scope.traceId()))
                .tag("user.id", safe(scope.userId()))
                .tag("session.id", safe(scope.sessionId()));
        if (scope.chatId() != null) {
            rootSpan.tag("chat.id", String.valueOf(scope.chatId()));
        }
        state.setRootSpan(rootSpan.start());

        if (agentMetrics != null && state.markAgentInvoked()) {
            agentMetrics.recordAgentInvoke(agentName);
        }

        log.info("[V6-Hook] PreCall | agent={} | traceId={} | userId={} | sessionId={} | chatId={}",
                agentName, scope.traceId(), scope.userId(), scope.sessionId(), scope.chatId());
    }

    private void onPreReasoning(PreReasoningEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        if (!isRootAgent(agentName)) {
            state.setReasoningStartNanos(System.nanoTime());
            log.debug("[V6-Hook] Subagent PreReasoning | subagent={} | traceId={} | model={}",
                    agentName, state.scope().traceId(), event.getModelName());
            return;
        }

        int round = state.nextReasoningRound();
        state.setReasoningStartNanos(System.nanoTime());
        state.resetRoundDispatch();

        Span parent = state.rootSpan();
        Span reasoningSpan = (parent != null ? tracer.nextSpan(parent) : tracer.nextSpan())
                .name("Reasoning." + agentName + "#" + round)
                .tag("agent.name", agentName)
                .tag("reasoning.round", String.valueOf(round))
                .tag("model.name", safe(event.getModelName()))
                .tag("trace.id", safe(state.scope().traceId()));
        state.setActiveReasoningSpan(reasoningSpan.start());
        if (state.hasSubagentActivity()) {
            state.emitEvent(V6ProgressEvent.rootThinking(round));
        }

        log.debug("[V6-Hook] PreReasoning | traceId={} | round={} | model={}",
                state.scope().traceId(), round, event.getModelName());
    }

    @SuppressWarnings("deprecation")
    private void onPostReasoning(PostReasoningEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        long durationMs = elapsedMs(state.reasoningStartNanos());
        if (agentMetrics != null) {
            agentMetrics.recordPlannerCall(durationMs);
        }

        Msg reasoningMsg = event.getReasoningMessage();
        ChatUsage usage = reasoningMsg == null ? null : reasoningMsg.getChatUsage();
        if (usage != null) {
            state.addTokenUsage(usage.getInputTokens(), usage.getOutputTokens());
        }

        if (isRootAgent(agentName)) {
            Span reasoningSpan = state.takeActiveReasoningSpan();
            if (reasoningSpan != null) {
                if (usage != null) {
                    reasoningSpan.tag("gen_ai.usage.input_tokens", String.valueOf(usage.getInputTokens()));
                    reasoningSpan.tag("gen_ai.usage.output_tokens", String.valueOf(usage.getOutputTokens()));
                }
                reasoningSpan.tag("success", "true");
                reasoningSpan.end();
            }
            if (reasoningMsg != null && reasoningMsg.hasContentBlocks(ToolUseBlock.class)) {
                state.clearPreamble();
            }
        }

        if (isCancelled(state)) {
            event.stopAgent();
            log.info("[V6-Hook] PostReasoning 检测到停止信号，协作式退出 | traceId={}", state.scope().traceId());
        }
    }

    private void onPreActing(PreActingEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        ToolUseBlock toolUse = event.getToolUse();
        String toolName = toolUse != null ? safe(toolUse.getName()) : "unknown";
        String callId = toolUse != null && toolUse.getId() != null ? toolUse.getId() : toolName + "-" + System.nanoTime();
        Map<String, Object> input = toolUse != null ? toolUse.getInput() : Map.of();

        boolean isRoot = isRootAgent(agentName);
        boolean isOrchestratorControl = isRoot && ORCHESTRATOR_CONTROL_TOOLS.contains(toolName);
        String runId = isRoot ? "root" : state.resolveSubagentRunId(agentInstanceKey(event));

        Span parent = state.rootSpan();
        Span toolSpan = (parent != null ? tracer.nextSpan(parent) : tracer.nextSpan())
                .name("Tool." + toolName)
                .tag("tool.name", toolName)
                .tag("tool.call_id", callId)
                .tag("agent.name", agentName)
                .tag("trace.id", safe(state.scope().traceId()));
        state.putToolCall(callId, toolSpan.start(), System.nanoTime(), runId, isOrchestratorControl);

        if (isOrchestratorControl) {
            if (ORCHESTRATOR_DISPATCH_TOOLS.contains(toolName)) {
                Object targetAgent = input != null ? input.get("agent_id") : null;
                if (targetAgent != null && !String.valueOf(targetAgent).isBlank()) {
                    List<String> batch = state.recordDispatchedAgent(String.valueOf(targetAgent));
                    state.emitEvent(V6ProgressEvent.dispatch(Math.max(1, state.reasoningRounds()), batch));
                }
            }
            log.info("[V6-Hook] Orchestrator Control PreActing | traceId={} | tool={} | input={}",
                    state.scope().traceId(), toolName, input);
            return;
        }

        AgentTool agentTool = event.getToolkit() != null ? event.getToolkit().getTool(toolName) : null;
        ToolSemanticFormatter.FormattedTool formatted = ToolSemanticFormatter.format(toolName, agentTool, input);
        state.emitEvent(V6ProgressEvent.toolStart(
                runId, callId, agentName, toolName, formatted.label(), formatted.detail(), formatted.verb()));
        log.info("[V6-Hook] PreActing | traceId={} | agent={} | runId={} | tool={} | label={}",
                state.scope().traceId(), agentName, runId, toolName, formatted.label());
    }

    @SuppressWarnings("deprecation")
    private void onPostActing(PostActingEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        ToolUseBlock toolUse = event.getToolUse();
        ToolResultBlock result = event.getToolResult();
        String toolName = toolUse != null ? safe(toolUse.getName()) : "unknown";
        String callId = toolUse != null && toolUse.getId() != null ? toolUse.getId() : toolName;

        ObservabilityRunState.ActiveToolCall activeCall = state.takeToolCall(callId);
        long durationMs = activeCall != null ? elapsedMs(activeCall.startNanos()) : 0L;
        String runId = activeCall != null
                ? activeCall.subagentRunId()
                : (isRootAgent(agentName) ? "root" : state.resolveSubagentRunId(agentInstanceKey(event)));
        boolean isOrchestratorControl = activeCall != null
                ? activeCall.orchestratorControlTool()
                : (isRootAgent(agentName) && ORCHESTRATOR_CONTROL_TOOLS.contains(toolName));

        boolean success = isToolSuccess(result);
        String outputText = extractText(result);
        state.recordToolExecuted(toolName);

        if (isTravelTaskMutationSuccess(toolName, success, outputText)) {
            state.markTasksMutated();
        }

        if (agentMetrics != null) {
            agentMetrics.recordToolCall(durationMs, success);
        }

        Span toolSpan = activeCall != null ? activeCall.span() : null;
        if (toolSpan != null) {
            toolSpan.tag("success", String.valueOf(success));
            if (result != null && result.getState() != null) {
                toolSpan.tag("tool.state", result.getState().name());
            }
            toolSpan.end();
        }

        if (!isOrchestratorControl) {
            state.emitEvent(V6ProgressEvent.toolDone(runId, callId, agentName, toolName, success, durationMs));
        }
        log.info("[V6-Hook] PostActing | traceId={} | agent={} | tool={} | success={} | durationMs={} | tasksMutated={}",
                state.scope().traceId(), agentName, toolName, success, durationMs, state.isTasksMutated());

        if (isCancelled(state)) {
            event.stopAgent();
            log.info("[V6-Hook] PostActing 检测到停止信号，协作式退出 | traceId={}", state.scope().traceId());
        }
    }

    private void onPostCall(PostCallEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        if (!isRootAgent(agentName)) {
            ObservabilityRunState.SubagentRun sub = state.finishSubagentRun(agentInstanceKey(event));
            long durationMs = sub != null ? elapsedMs(sub.startNanos()) : 0L;
            String runId = sub != null ? sub.runId() : "sub-unknown";
            if (sub != null && sub.span() != null) {
                sub.span().tag("success", "true");
                sub.span().end();
            }
            state.emitEvent(V6ProgressEvent.subagentDone(runId, agentName, true, durationMs));
            log.info("[V6-Hook] Subagent PostCall | subagent={} | runId={} | traceId={} | durationMs={}",
                    agentName, runId, state.scope().traceId(), durationMs);
            return;
        }

        if (!state.markFinished()) {
            return;
        }
        long durationMs = elapsedMs(state.callStartNanos());

        if (agentMetrics != null) {
            agentMetrics.recordAgentFinish(agentName, durationMs);
        }

        Span reasoningSpan = state.takeActiveReasoningSpan();
        if (reasoningSpan != null) {
            reasoningSpan.tag("success", "true");
            reasoningSpan.end();
        }
        state.closeDanglingToolSpans();

        Span rootSpan = state.rootSpan();
        if (rootSpan != null) {
            rootSpan.tag("success", "true");
            rootSpan.tag("reasoning.rounds", String.valueOf(state.reasoningRounds()));
            rootSpan.tag("gen_ai.usage.input_tokens", String.valueOf(state.inputTokens()));
            rootSpan.tag("gen_ai.usage.output_tokens", String.valueOf(state.outputTokens()));
            rootSpan.tag("tasks.mutated", String.valueOf(state.isTasksMutated()));
            rootSpan.end();
        }

        log.info("[V6-Hook] PostCall | traceId={} | rounds={} | tools={} | inputTokens={} | outputTokens={} | tasksMutated={} | durationMs={}",
                state.scope().traceId(),
                state.reasoningRounds(),
                state.executedTools(),
                state.inputTokens(),
                state.outputTokens(),
                state.isTasksMutated(),
                durationMs);
    }

    private void onError(ErrorEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        Throwable error = event.getError();
        if (!isRootAgent(agentName)) {
            ObservabilityRunState.SubagentRun sub = state.finishSubagentRun(agentInstanceKey(event));
            long durationMs = sub != null ? elapsedMs(sub.startNanos()) : 0L;
            String runId = sub != null ? sub.runId() : "sub-unknown";
            if (sub != null && sub.span() != null) {
                if (error != null) {
                    sub.span().error(error);
                    sub.span().tag("error.type", error.getClass().getSimpleName());
                }
                sub.span().tag("success", "false");
                sub.span().end();
            }
            state.emitEvent(V6ProgressEvent.subagentDone(runId, agentName, false, durationMs));
            log.error("[V6-Hook] Subagent Error | subagent={} | runId={} | traceId={} | durationMs={}",
                    agentName, runId, state.scope().traceId(), durationMs, error);
            return;
        }

        if (!state.markFinished()) {
            return;
        }
        long durationMs = elapsedMs(state.callStartNanos());

        if (agentMetrics != null) {
            agentMetrics.recordAgentFinish(agentName, durationMs);
        }

        Span reasoningSpan = state.takeActiveReasoningSpan();
        if (reasoningSpan != null) {
            if (error != null) {
                reasoningSpan.error(error);
            }
            reasoningSpan.tag("success", "false");
            reasoningSpan.end();
        }
        state.closeDanglingToolSpans();

        Span rootSpan = state.rootSpan();
        if (rootSpan != null) {
            if (error != null) {
                rootSpan.error(error);
                rootSpan.tag("error.type", error.getClass().getSimpleName());
            }
            rootSpan.tag("success", "false");
            rootSpan.end();
        }

        log.error("[V6-Hook] Error | traceId={} | agent={} | durationMs={}",
                state.scope().traceId(), agentName, durationMs, error);
    }

    private boolean isCancelled(ObservabilityRunState state) {
        return cancellationChecker != null
                && state.scope().traceId() != null
                && cancellationChecker.test(state.scope().traceId());
    }

    private static String extractTaskSummary(List<Msg> inputMessages) {
        if (inputMessages == null || inputMessages.isEmpty()) {
            return "";
        }
        String candidate = null;
        for (int i = inputMessages.size() - 1; i >= 0; i--) {
            Msg msg = inputMessages.get(i);
            if (msg != null && msg.getRole() == MsgRole.USER) {
                String text = msg.getTextContent();
                if (text != null && !text.isBlank()) {
                    candidate = text;
                    break;
                }
            }
        }
        if (candidate == null) {
            for (int i = inputMessages.size() - 1; i >= 0; i--) {
                Msg msg = inputMessages.get(i);
                if (msg != null && msg.getTextContent() != null && !msg.getTextContent().isBlank()) {
                    candidate = msg.getTextContent();
                    break;
                }
            }
        }
        if (candidate == null) {
            return "";
        }
        String normalized = candidate.replaceAll("\\s+", " ").trim();
        return normalized.length() <= 68 ? normalized : normalized.substring(0, 67) + "…";
    }

    private static String agentInstanceKey(HookEvent event) {
        String name = agentName(event);
        return event.getAgent() != null ? name + "#" + System.identityHashCode(event.getAgent()) : name;
    }

    private static boolean isToolSuccess(ToolResultBlock result) {
        if (result == null) {
            return false;
        }
        ToolResultState state = result.getState();
        return state == null || (state != ToolResultState.ERROR
                && state != ToolResultState.DENIED
                && state != ToolResultState.INTERRUPTED);
    }

    private static boolean isTravelTaskMutationSuccess(String toolName, boolean toolOk, String outputText) {
        if (!toolOk || !TASK_MUTATION_TOOLS.contains(toolName) || outputText == null) {
            return false;
        }
        if ("replacePendingTasks".equals(toolName)) {
            return outputText.contains("已替换当前窗口");
        }
        return outputText.contains("→");
    }

    private static String extractText(ToolResultBlock result) {
        if (result == null || result.getOutput() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : result.getOutput()) {
            if (block instanceof TextBlock textBlock && textBlock.getText() != null) {
                sb.append(textBlock.getText());
            }
        }
        return sb.toString();
    }

    private static boolean isRootAgent(String agentName) {
        return ROOT_AGENT_NAME.equals(agentName);
    }

    private static String agentName(HookEvent event) {
        if (event.getAgent() != null && event.getAgent().getName() != null) {
            return event.getAgent().getName();
        }
        return ROOT_AGENT_NAME;
    }

    private static long elapsedMs(long startNanos) {
        if (startNanos <= 0L) {
            return 0L;
        }
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
