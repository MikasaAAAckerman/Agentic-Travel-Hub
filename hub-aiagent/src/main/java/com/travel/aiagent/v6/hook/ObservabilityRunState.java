package com.travel.aiagent.v6.hook;

import com.travel.aiagent.v6.tool.TravelRunScope;
import io.agentscope.core.agent.Agent;
import io.micrometer.tracing.Span;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 单次运行周期内的可观测性与结构化 SSE 进度状态容器，显式挂载在 {@code RuntimeContext}
 * 中传递（零 {@code ThreadLocal} 存储）。
 */
public final class ObservabilityRunState {

    private final TravelRunScope scope;
    private final Consumer<String> progressSink;
    private final AtomicBoolean tasksMutated = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final Set<String> executedTools = ConcurrentHashMap.newKeySet();
    private final AtomicInteger reasoningRounds = new AtomicInteger(0);
    private final AtomicInteger inputTokens = new AtomicInteger(0);
    private final AtomicInteger outputTokens = new AtomicInteger(0);
    private final AtomicLong callStartNanos = new AtomicLong(0L);
    private final AtomicLong reasoningStartNanos = new AtomicLong(0L);
    private final AtomicBoolean agentInvoked = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final AtomicBoolean subagentActivity = new AtomicBoolean(false);
    private final AtomicReference<Span> rootSpan = new AtomicReference<>();
    private final AtomicReference<Span> activeReasoningSpan = new AtomicReference<>();
    private final AtomicReference<V6LlmCallRecorder.ReasoningSnapshot> pendingReasoningSnapshot = new AtomicReference<>();
    private final AtomicReference<Runnable> preambleClearCallback = new AtomicReference<>();

    private final AtomicLong subagentRunSeq = new AtomicLong(0L);
    private final ConcurrentHashMap<String, SubagentRun> activeSubagentRuns = new ConcurrentHashMap<>();
    // 不同专家的模型响应可能使用相同的工具调用 ID。
    private record ToolKey(String runId, String callId) {}
    private final ConcurrentHashMap<ToolKey, ActiveToolCall> activeToolCalls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Span>> pendingDispatchSpans = new ConcurrentHashMap<>();
    private final Set<String> dispatchedAgentsInRound = Collections.synchronizedSet(new LinkedHashSet<>());

    static final class SubagentRun {
        private final String runId;
        private final String agentName;
        private final Span span;
        private final long startNanos;
        private final AtomicInteger reasoningRounds = new AtomicInteger(0);
        private final AtomicLong reasoningStartNanos = new AtomicLong(0L);
        private final AtomicReference<Span> activeReasoningSpan = new AtomicReference<>();
        private final AtomicReference<V6LlmCallRecorder.ReasoningSnapshot> pendingReasoningSnapshot = new AtomicReference<>();

        SubagentRun(String runId, String agentName, Span span, long startNanos) {
            this.runId = runId;
            this.agentName = agentName;
            this.span = span;
            this.startNanos = startNanos;
        }

        String runId() {
            return runId;
        }

        String agentName() {
            return agentName;
        }

        Span span() {
            return span;
        }

        long startNanos() {
            return startNanos;
        }

        int nextReasoningRound() {
            return reasoningRounds.incrementAndGet();
        }

        int reasoningRounds() {
            return reasoningRounds.get();
        }

        void setReasoningStartNanos(long nanos) {
            reasoningStartNanos.set(nanos);
        }

        long reasoningStartNanos() {
            return reasoningStartNanos.get();
        }

        void setActiveReasoningSpan(Span reasoningSpan) {
            activeReasoningSpan.set(reasoningSpan);
        }

        Span takeActiveReasoningSpan() {
            return activeReasoningSpan.getAndSet(null);
        }

        void setPendingReasoningSnapshot(V6LlmCallRecorder.ReasoningSnapshot snapshot) {
            pendingReasoningSnapshot.set(snapshot);
        }

        V6LlmCallRecorder.ReasoningSnapshot takePendingReasoningSnapshot() {
            return pendingReasoningSnapshot.getAndSet(null);
        }
    }

    record ActiveToolCall(Span span,
                          long startNanos,
                          String subagentRunId,
                          boolean orchestratorControlTool,
                          String dispatchTarget) {
    }

    public ObservabilityRunState(TravelRunScope scope, Consumer<String> progressSink) {
        this.scope = scope;
        this.progressSink = progressSink;
    }

    public TravelRunScope scope() {
        return scope;
    }

    public void emitProgress(String line) {
        if (progressSink != null && line != null && !line.isEmpty()) {
            progressSink.accept(line);
        }
    }

    public void emitEvent(V6ProgressEvent event) {
        if (event != null) {
            emitProgress(event.toSsePayload() + "\n");
        }
    }

    public void onPreambleCleared(Runnable callback) {
        preambleClearCallback.set(callback);
    }

    public void clearPreamble() {
        Runnable callback = preambleClearCallback.get();
        if (callback != null) {
            callback.run();
        }
        emitEvent(V6ProgressEvent.clearPreamble());
    }

    public void markTasksMutated() {
        tasksMutated.set(true);
    }

    public boolean isTasksMutated() {
        return tasksMutated.get();
    }

    public void recordToolExecuted(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            executedTools.add(toolName);
        }
    }

    public Set<String> executedTools() {
        return Collections.unmodifiableSet(executedTools);
    }

    public int nextReasoningRound() {
        return reasoningRounds.incrementAndGet();
    }

    public int reasoningRounds() {
        return reasoningRounds.get();
    }

    public void addTokenUsage(int input, int output) {
        if (input > 0) {
            inputTokens.addAndGet(input);
        }
        if (output > 0) {
            outputTokens.addAndGet(output);
        }
    }

    public int inputTokens() {
        return inputTokens.get();
    }

    public int outputTokens() {
        return outputTokens.get();
    }

    void markCallStarted(long nanos) {
        callStartNanos.compareAndSet(0L, nanos);
    }

    long callStartNanos() {
        return callStartNanos.get();
    }

    void setReasoningStartNanos(long nanos) {
        reasoningStartNanos.set(nanos);
    }

    long reasoningStartNanos() {
        return reasoningStartNanos.get();
    }

    boolean markAgentInvoked() {
        return agentInvoked.compareAndSet(false, true);
    }

    boolean markFinished() {
        return finished.compareAndSet(false, true);
    }

    boolean hasSubagentActivity() {
        return subagentActivity.get();
    }

    void resetRoundDispatch() {
        dispatchedAgentsInRound.clear();
    }

    List<String> recordDispatchedAgent(String agentId) {
        if (agentId != null && !agentId.isBlank()) {
            subagentActivity.set(true);
            dispatchedAgentsInRound.add(agentId.trim());
        }
        synchronized (dispatchedAgentsInRound) {
            return List.copyOf(dispatchedAgentsInRound);
        }
    }

    void setRootSpan(Span span) {
        rootSpan.set(span);
    }

    Span rootSpan() {
        return rootSpan.get();
    }

    void setActiveReasoningSpan(Span span) {
        activeReasoningSpan.set(span);
    }

    Span takeActiveReasoningSpan() {
        return activeReasoningSpan.getAndSet(null);
    }

    void setPendingReasoningSnapshot(V6LlmCallRecorder.ReasoningSnapshot snapshot) {
        pendingReasoningSnapshot.set(snapshot);
    }

    V6LlmCallRecorder.ReasoningSnapshot takePendingReasoningSnapshot() {
        return pendingReasoningSnapshot.getAndSet(null);
    }

    void pushPendingDispatchSpan(String targetAgentId, Span spawnSpan) {
        if (targetAgentId == null || targetAgentId.isBlank() || spawnSpan == null) {
            return;
        }
        Deque<Span> queue = pendingDispatchSpans.computeIfAbsent(targetAgentId.trim(), k -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(spawnSpan);
        }
    }

    Span pollPendingDispatchSpan(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            return null;
        }
        Deque<Span> queue = pendingDispatchSpans.get(agentName.trim());
        if (queue == null) {
            return null;
        }
        synchronized (queue) {
            return queue.pollFirst();
        }
    }

    void removePendingDispatchSpan(String targetAgentId, Span spawnSpan) {
        if (targetAgentId == null || targetAgentId.isBlank() || spawnSpan == null) {
            return;
        }
        Deque<Span> queue = pendingDispatchSpans.get(targetAgentId.trim());
        if (queue == null) {
            return;
        }
        synchronized (queue) {
            queue.removeFirstOccurrence(spawnSpan);
        }
    }

    String startSubagentRun(String agentInstanceKey, String agentName, Span span, long startNanos) {
        subagentActivity.set(true);
        String runId = "sub-" + subagentRunSeq.incrementAndGet();
        if (agentInstanceKey != null) {
            activeSubagentRuns.put(agentInstanceKey, new SubagentRun(runId, agentName, span, startNanos));
        }
        return runId;
    }

    SubagentRun getSubagentRun(String agentInstanceKey) {
        return agentInstanceKey == null ? null : activeSubagentRuns.get(agentInstanceKey);
    }

    String resolveSubagentRunId(String agentInstanceKey) {
        SubagentRun run = getSubagentRun(agentInstanceKey);
        return run != null ? run.runId() : "root";
    }

    int resolveSubagentRound(Agent agent) {
        if (agent == null || agent.getName() == null) {
            return 0;
        }
        SubagentRun run = getSubagentRun(agentInstanceKey(agent, agent.getName()));
        return run != null ? run.reasoningRounds() : 0;
    }

    static String agentInstanceKey(Agent agent, String agentName) {
        return agent != null ? agentName + "#" + System.identityHashCode(agent) : agentName;
    }

    SubagentRun finishSubagentRun(String agentInstanceKey) {
        return agentInstanceKey == null ? null : activeSubagentRuns.remove(agentInstanceKey);
    }

    /** 注册表移除句柄后，运行中的 Hook 仍能看到取消状态。 */
    public void markCancelled() {
        cancelled.set(true);
    }

    boolean isCancelled() {
        return cancelled.get();
    }

    void putToolCall(String callId,
                     Span span,
                     long startNanos,
                     String subagentRunId,
                     boolean orchestratorControlTool,
                     String dispatchTarget) {
        if (callId == null) {
            return;
        }
        activeToolCalls.put(
                new ToolKey(subagentRunId, callId),
                new ActiveToolCall(span, startNanos, subagentRunId, orchestratorControlTool, dispatchTarget));
    }

    ActiveToolCall takeToolCall(String runId, String callId) {
        return activeToolCalls.remove(new ToolKey(runId, callId));
    }

    /** 仅移除本次执行的未闭合工具；与正常回调竞争时只有移除成功者负责结束 Span。 */
    void closeDanglingToolSpansForRun(String runId) {
        activeToolCalls.forEach((key, entry) -> {
            if ((runId == null || runId.equals(key.runId()))
                    && activeToolCalls.remove(key, entry) && entry.span() != null) {
                entry.span().tag("success", "false");
                entry.span().end();
            }
        });
    }

    void closeDanglingToolSpans() {
        closeDanglingToolSpansForRun(null);
        pendingDispatchSpans.clear();
        for (String agentKey : activeSubagentRuns.keySet()) {
            SubagentRun run = activeSubagentRuns.remove(agentKey);
            if (run != null) {
                Span danglingReasoning = run.takeActiveReasoningSpan();
                if (danglingReasoning != null) {
                    danglingReasoning.tag("success", "false");
                    danglingReasoning.end();
                }
                if (run.span() != null) {
                    run.span().tag("success", "false");
                    run.span().end();
                }
            }
        }
    }
}
