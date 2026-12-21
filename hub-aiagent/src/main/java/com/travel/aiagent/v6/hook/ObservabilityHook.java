package com.travel.aiagent.v6.hook;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.v6.tool.TravelRunScope;
import com.travel.aiagent.v6.grounding.EvidenceRegistry;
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
 * v6 统一可观测性 {@link Hook}：负责链路追踪（Span）、监控指标、ELK MDC 桥接、
 * 结构化 SSE 执行树事件推送、行程变更感知与协作式停止取消（零 {@code ThreadLocal} 依赖）。
 */
@Slf4j
public class ObservabilityHook implements Hook {

    /**
     * AgentScope {@code AgentBase} 在 Reactor Context 中存放 {@link RuntimeContext} 的固定键名。
     */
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

    private final Tracer tracer;
    private final AgentMetrics agentMetrics;
    private final ObservabilityRunState fallbackState;
    private final Predicate<String> cancellationChecker;
    private final V6LlmCallRecorder llmCallRecorder;

    public ObservabilityHook(Tracer tracer, AgentMetrics agentMetrics) {
        this(tracer, agentMetrics, null, null, null);
    }

    public ObservabilityHook(Tracer tracer,
                             AgentMetrics agentMetrics,
                             Predicate<String> cancellationChecker) {
        this(tracer, agentMetrics, null, cancellationChecker, null);
    }

    public ObservabilityHook(Tracer tracer,
                             AgentMetrics agentMetrics,
                             ObservabilityRunState fallbackState,
                             Predicate<String> cancellationChecker) {
        this(tracer, agentMetrics, fallbackState, cancellationChecker, null);
    }

    public ObservabilityHook(Tracer tracer,
                             AgentMetrics agentMetrics,
                             ObservabilityRunState fallbackState,
                             Predicate<String> cancellationChecker,
                             LlmCallLogService llmCallLogService) {
        this.tracer = tracer != null ? tracer : Tracer.NOOP;
        this.agentMetrics = agentMetrics;
        this.fallbackState = fallbackState;
        this.cancellationChecker = cancellationChecker;
        this.llmCallRecorder = new V6LlmCallRecorder(llmCallLogService);
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        return Mono.deferContextual(ctxView -> {
            ObservabilityRunState state = resolveState(ctxView);
            if (state != null) {
                handleEvent(event, state, ctxView);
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
    private void handleEvent(HookEvent event, ObservabilityRunState state, ContextView context) {
        try (V6MdcScope ignored = openEventMdcScope(event, state)) {
            if (log.isDebugEnabled()) {
                log.debug("[V6-Hook] handleEvent | type={} | event={}",
                        event.getClass().getSimpleName(), JSON.toJSONString(event));
            }
            switch (event) {
                case PreCallEvent preCall -> onPreCall(preCall, state);
                case PreReasoningEvent preReasoning -> onPreReasoning(preReasoning, state);
                case PostReasoningEvent postReasoning -> onPostReasoning(postReasoning, state);
                case PreActingEvent preActing -> onPreActing(preActing, state);
                case PostActingEvent postActing -> onPostActing(postActing, state);
                case PostCallEvent postCall -> {
                    onPostCall(postCall, state);
                    RuntimeContext runtime = context.getOrDefault(RUNTIME_CONTEXT_KEY, null);
                    EvidenceRegistry registry = runtime == null ? null : runtime.get(EvidenceRegistry.class);
                    if (registry != null && postCall.getFinalMessage() != null) {
                        registry.audit(agentName(postCall), postCall.getFinalMessage().getTextContent());
                    }
                }
                case ErrorEvent errorEvent -> onError(errorEvent, state);
                default -> {
                    // Chunk / summary 等流式增量事件由 HarnessTravelEngine 订阅 Flux 直接处理，此处忽略。
                }
            }
        }
    }

    private V6MdcScope openEventMdcScope(HookEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        boolean isRoot = isRootAgent(agentName);
        ObservabilityRunState.SubagentRun sub = isRoot ? null : state.getSubagentRun(agentInstanceKey(event));
        int round = isRoot ? state.reasoningRounds() : (sub != null ? sub.reasoningRounds() : 0);
        String subAgentName = isRoot ? null : agentName;
        return V6MdcScope.open(state.scope(), agentName, subAgentName, round, resolveEventType(event, isRoot));
    }

    private String resolveEventType(HookEvent event, boolean isRoot) {
        return switch (event) {
            case PreCallEvent ignored -> isRoot
                    ? AgentEventType.ORCHESTRATOR_ROUND.getType()
                    : AgentEventType.AGENT_INVOKE.getType();
            case PreReasoningEvent ignored -> AgentEventType.PLANNER_INPUT.getType();
            case PostReasoningEvent ignored -> AgentEventType.PLANNER_OUTPUT.getType();
            case PreActingEvent preActing -> {
                String toolName = preActing.getToolUse() != null ? safe(preActing.getToolUse().getName()) : "";
                yield (isRoot && ORCHESTRATOR_DISPATCH_TOOLS.contains(toolName))
                        ? AgentEventType.TASK_DISPATCH.getType()
                        : AgentEventType.TOOL_CALL.getType();
            }
            case PostActingEvent postActing -> isToolSuccess(postActing.getToolResult())
                    ? AgentEventType.TOOL_FINISH.getType()
                    : AgentEventType.TOOL_ERROR.getType();
            case PostCallEvent ignored -> isRoot
                    ? AgentEventType.ORCHESTRATOR_FINISH.getType()
                    : AgentEventType.AGENT_FINISH.getType();
            case ErrorEvent ignored -> AgentEventType.ERROR.getType();
            default -> AgentEventType.UNKNOWN.getType();
        };
    }

    private void onPreCall(PreCallEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        TravelRunScope scope = state.scope();
        if (!isRootAgent(agentName)) {
            Span spawnParent = state.pollPendingDispatchSpan(agentName);
            Span parent = spawnParent != null ? spawnParent : state.rootSpan();
            Span subagentSpan = nextChildSpan(parent)
                    .name("Subagent." + agentName)
                    .tag("subagent.name", agentName)
                    .tag("trace.id", safe(scope.traceId()))
                    .tag("user.id", safe(scope.userId()))
                    .tag("session.id", safe(scope.sessionId()));

            String runId = state.startSubagentRun(
                    agentInstanceKey(event), agentName, subagentSpan.start(), System.nanoTime());
            String taskSummary = extractTaskSummary(event.getInputMessages());
            V6MdcScope.setPlannerInput(taskSummary);
            state.emitEvent(V6ProgressEvent.subagentStart(runId, agentName, taskSummary));
            log.info("[V6-Hook] Subagent PreCall | subagent={} | runId={} | traceId={}",
                    agentName, runId, scope.traceId());
            return;
        }

        state.markCallStarted(System.nanoTime());
        V6MdcScope.setPlannerInput(extractTaskSummary(event.getInputMessages()));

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
            ObservabilityRunState.SubagentRun sub = state.getSubagentRun(agentInstanceKey(event));
            int round = sub != null ? sub.nextReasoningRound() : 1;
            V6MdcScope.setRound(round);
            V6MdcScope.setPlannerInput(extractTaskSummary(event.getInputMessages()));
            if (sub != null) {
                sub.setReasoningStartNanos(System.nanoTime());
                if (llmCallRecorder.isEnabled()) {
                    sub.setPendingReasoningSnapshot(llmCallRecorder.captureInput(
                            round, sub.runId(), agentName, event.getModelName(),
                            event.getSystemMessage(), event.getInputMessages()));
                }
                Span parent = sub.span() != null ? sub.span() : state.rootSpan();
                Span reasoningSpan = nextChildSpan(parent)
                        .name("Reasoning." + agentName + "#" + round)
                        .tag("agent.name", agentName)
                        .tag("subagent.name", agentName)
                        .tag("reasoning.round", String.valueOf(round))
                        .tag("model.name", safe(event.getModelName()))
                        .tag("trace.id", safe(state.scope().traceId()));
                sub.setActiveReasoningSpan(reasoningSpan.start());
            } else {
                state.setReasoningStartNanos(System.nanoTime());
            }
            log.debug("[V6-Hook] Subagent PreReasoning | subagent={} | round={} | traceId={} | model={}",
                    agentName, round, state.scope().traceId(), event.getModelName());
            return;
        }

        int round = state.nextReasoningRound();
        V6MdcScope.setRound(round);
        V6MdcScope.setPlannerInput(extractTaskSummary(event.getInputMessages()));
        state.setReasoningStartNanos(System.nanoTime());
        if (llmCallRecorder.isEnabled()) {
            state.setPendingReasoningSnapshot(llmCallRecorder.captureInput(
                    round, "root", agentName, event.getModelName(),
                    event.getSystemMessage(), event.getInputMessages()));
        }
        state.resetRoundDispatch();

        Span reasoningSpan = nextChildSpan(state.rootSpan())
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
        boolean isRoot = isRootAgent(agentName);
        ObservabilityRunState.SubagentRun sub = isRoot ? null : state.getSubagentRun(agentInstanceKey(event));
        long startNanos = sub != null ? sub.reasoningStartNanos() : state.reasoningStartNanos();
        long durationMs = elapsedMs(startNanos);
        if (isRoot && agentMetrics != null) {
            agentMetrics.recordPlannerCall(durationMs);
        }

        Msg reasoningMsg = event.getReasoningMessage();
        ChatUsage usage = reasoningMsg == null ? null : reasoningMsg.getChatUsage();
        if (usage != null) {
            state.addTokenUsage(usage.getInputTokens(), usage.getOutputTokens());
        }

        List<ToolUseBlock> toolUses = reasoningMsg != null
                ? reasoningMsg.getContentBlocks(ToolUseBlock.class)
                : List.of();
        boolean hasToolCalls = toolUses != null && !toolUses.isEmpty();
        String action = hasToolCalls ? "TOOL_CALL" : "FINISH";
        String plannedTools = hasToolCalls
                ? toolUses.stream().map(ToolUseBlock::getName).filter(n -> n != null && !n.isBlank())
                        .collect(java.util.stream.Collectors.joining(","))
                : "";
        V6MdcScope.setPlannerAction(action);
        V6MdcScope.setToolNames(plannedTools);
        V6MdcScope.setPlannerOutput(reasoningMsg != null && !safe(reasoningMsg.getTextContent()).isBlank()
                ? reasoningMsg.getTextContent()
                : plannedTools);

        Span reasoningSpan = isRoot
                ? state.takeActiveReasoningSpan()
                : (sub != null ? sub.takeActiveReasoningSpan() : null);
        if (reasoningSpan != null) {
            if (usage != null) {
                reasoningSpan.tag("gen_ai.usage.input_tokens", String.valueOf(usage.getInputTokens()));
                reasoningSpan.tag("gen_ai.usage.output_tokens", String.valueOf(usage.getOutputTokens()));
            }
            reasoningSpan.tag("success", "true");
            reasoningSpan.end();
        }
        if (isRoot && hasToolCalls) {
            state.clearPreamble();
        }

        V6LlmCallRecorder.ReasoningSnapshot snapshot = isRoot
                ? state.takePendingReasoningSnapshot()
                : (sub != null ? sub.takePendingReasoningSnapshot() : null);
        llmCallRecorder.recordSuccess(snapshot, reasoningMsg, durationMs);

        int round = isRoot ? state.reasoningRounds() : (sub != null ? sub.reasoningRounds() : 0);
        log.info("[V6-Hook] PostReasoning | agent={} | round={} | action={} | tools={} | durationMs={} | inputTokens={} | outputTokens={}",
                agentName,
                round,
                action,
                plannedTools,
                durationMs,
                usage != null ? usage.getInputTokens() : 0,
                usage != null ? usage.getOutputTokens() : 0);

        if (isCancelled(state)) {
            event.stopAgent();
            log.info("[V6-Hook] PostReasoning 检测到停止信号，协作式退出 | traceId={}", state.scope().traceId());
        }
    }

    private void onPreActing(PreActingEvent event, ObservabilityRunState state) {
        String agentName = agentName(event);
        ToolUseBlock toolUse = event.getToolUse();
        String toolName = toolUse != null ? safe(toolUse.getName()) : "unknown";
        String callId = toolUse != null && toolUse.getId() != null ? toolUse.getId() : toolName;
        Map<String, Object> input = toolUse != null ? toolUse.getInput() : Map.of();

        boolean isRoot = isRootAgent(agentName);
        boolean isOrchestratorControl = isRoot && ORCHESTRATOR_CONTROL_TOOLS.contains(toolName);
        ObservabilityRunState.SubagentRun sub = isRoot ? null : state.getSubagentRun(agentInstanceKey(event));
        String runId = sub != null ? sub.runId() : "root";

        String dispatchTarget = null;
        if (isOrchestratorControl && ORCHESTRATOR_DISPATCH_TOOLS.contains(toolName) && input != null) {
            Object rawTarget = input.get("agent_id");
            if (rawTarget != null && !String.valueOf(rawTarget).isBlank()) {
                dispatchTarget = String.valueOf(rawTarget).trim();
            }
        }

        Span parent = (sub != null && sub.span() != null) ? sub.span() : state.rootSpan();
        String spanName = dispatchTarget != null ? "Tool." + toolName + ":" + dispatchTarget : "Tool." + toolName;
        Span toolSpanBuilder = nextChildSpan(parent)
                .name(spanName)
                .tag("tool.name", toolName)
                .tag("tool.call_id", callId)
                .tag("agent.name", agentName)
                .tag("trace.id", safe(state.scope().traceId()));
        if (sub != null) {
            toolSpanBuilder.tag("subagent.name", sub.agentName());
        }
        if (dispatchTarget != null) {
            toolSpanBuilder.tag("subagent.target", dispatchTarget);
        }
        Span startedToolSpan = toolSpanBuilder.start();
        if (dispatchTarget != null) {
            state.pushPendingDispatchSpan(dispatchTarget, startedToolSpan);
        }
        state.putToolCall(callId, startedToolSpan, System.nanoTime(), runId, isOrchestratorControl, dispatchTarget);
        V6MdcScope.setToolNames(toolName);
        if (dispatchTarget != null) {
            V6MdcScope.setSubAgentName(dispatchTarget);
            V6MdcScope.setPlannerAction("TASK_DISPATCH");
        }

        if (isOrchestratorControl) {
            if (dispatchTarget != null) {
                List<String> batch = state.recordDispatchedAgent(dispatchTarget);
                state.emitEvent(V6ProgressEvent.dispatch(Math.max(1, state.reasoningRounds()), batch));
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

        ObservabilityRunState.SubagentRun sub = isRootAgent(agentName) ? null : state.getSubagentRun(agentInstanceKey(event));
        if (!isRootAgent(agentName) && sub == null) {
            return; // 已退出专家的迟到回调不能消费主控或其他专家的工具记录
        }
        String runId = sub == null ? "root" : sub.runId();
        ObservabilityRunState.ActiveToolCall activeCall = state.takeToolCall(runId, callId);
        long durationMs = activeCall != null ? elapsedMs(activeCall.startNanos()) : 0L;
        boolean isOrchestratorControl = activeCall != null
                ? activeCall.orchestratorControlTool()
                : (isRootAgent(agentName) && ORCHESTRATOR_CONTROL_TOOLS.contains(toolName));

        boolean success = isToolSuccess(result);
        String outputText = extractText(result);
        state.recordToolExecuted(toolName);
        V6MdcScope.setToolNames(toolName);
        if (activeCall != null && activeCall.dispatchTarget() != null) {
            V6MdcScope.setSubAgentName(activeCall.dispatchTarget());
        }
        V6MdcScope.setWorkerConclusion(outputText);

        if (agentMetrics != null) {
            agentMetrics.recordToolCall(durationMs, success);
        }

        Span toolSpan = activeCall != null ? activeCall.span() : null;
        if (activeCall != null && activeCall.dispatchTarget() != null && toolSpan != null) {
            state.removePendingDispatchSpan(activeCall.dispatchTarget(), toolSpan);
        }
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
            int subRounds = sub != null ? sub.reasoningRounds() : 0;
            if (sub != null) {
                state.closeDanglingToolSpansForRun(sub.runId());
                sub.takePendingReasoningSnapshot();
                Span danglingReasoning = sub.takeActiveReasoningSpan();
                if (danglingReasoning != null) {
                    danglingReasoning.tag("success", "true");
                    danglingReasoning.end();
                }
                if (sub.span() != null) {
                    sub.span().tag("reasoning.rounds", String.valueOf(subRounds));
                    sub.span().tag("success", "true");
                    sub.span().end();
                }
            }
            if (event.getFinalMessage() != null) {
                V6MdcScope.setWorkerConclusion(event.getFinalMessage().getTextContent());
            }
            state.emitEvent(V6ProgressEvent.subagentDone(runId, agentName, true, durationMs));
            log.info("[V6-Hook] Subagent PostCall | subagent={} | runId={} | rounds={} | traceId={} | durationMs={}",
                    agentName, runId, subRounds, state.scope().traceId(), durationMs);
            return;
        }

        if (!state.markFinished()) {
            return;
        }
        long durationMs = elapsedMs(state.callStartNanos());
        V6MdcScope.setToolNames(String.join(",", state.executedTools()));
        if (event.getFinalMessage() != null) {
            V6MdcScope.setWorkerConclusion(event.getFinalMessage().getTextContent());
        }

        if (agentMetrics != null) {
            agentMetrics.recordAgentFinish(agentName, durationMs);
        }

        Span reasoningSpan = state.takeActiveReasoningSpan();
        state.takePendingReasoningSnapshot();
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
        if (error != null) {
            V6MdcScope.setWorkerConclusion(error.getMessage());
        }
        if (!isRootAgent(agentName)) {
            ObservabilityRunState.SubagentRun sub = state.finishSubagentRun(agentInstanceKey(event));
            long durationMs = sub != null ? elapsedMs(sub.startNanos()) : 0L;
            String runId = sub != null ? sub.runId() : "sub-unknown";
            int subRounds = sub != null ? sub.reasoningRounds() : 0;
            if (sub != null) {
                state.closeDanglingToolSpansForRun(sub.runId());
                llmCallRecorder.recordFailure(
                        sub.takePendingReasoningSnapshot(),
                        error,
                        elapsedMs(sub.reasoningStartNanos() > 0 ? sub.reasoningStartNanos() : sub.startNanos()));
                Span danglingReasoning = sub.takeActiveReasoningSpan();
                if (danglingReasoning != null) {
                    if (error != null) {
                        danglingReasoning.error(error);
                    }
                    danglingReasoning.tag("success", "false");
                    danglingReasoning.end();
                }
                if (sub.span() != null) {
                    if (error != null) {
                        sub.span().error(error);
                        sub.span().tag("error.type", error.getClass().getSimpleName());
                    }
                    sub.span().tag("reasoning.rounds", String.valueOf(subRounds));
                    sub.span().tag("success", "false");
                    sub.span().end();
                }
            }
            state.emitEvent(V6ProgressEvent.subagentDone(runId, agentName, false, durationMs));
            log.error("[V6-Hook] Subagent Error | subagent={} | runId={} | rounds={} | traceId={} | durationMs={}",
                    agentName, runId, subRounds, state.scope().traceId(), durationMs, error);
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
        llmCallRecorder.recordFailure(
                state.takePendingReasoningSnapshot(),
                error,
                elapsedMs(state.reasoningStartNanos() > 0 ? state.reasoningStartNanos() : state.callStartNanos()));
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
        return state.isCancelled() || cancellationChecker != null
                && state.scope().traceId() != null
                && cancellationChecker.test(state.scope().traceId());
    }

    private Span nextChildSpan(Span parent) {
        return parent != null ? tracer.nextSpan(parent) : tracer.nextSpan();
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
        return ObservabilityRunState.agentInstanceKey(event.getAgent(), agentName(event));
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
