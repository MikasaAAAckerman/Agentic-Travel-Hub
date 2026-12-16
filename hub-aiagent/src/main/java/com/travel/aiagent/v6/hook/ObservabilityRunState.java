package com.travel.aiagent.v6.hook;

import com.travel.aiagent.v6.tool.TravelRunScope;
import io.micrometer.tracing.Span;

import java.util.Collections;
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
 * Per-run observability and structured SSE progress state attached explicitly to
 * {@code RuntimeContext} (zero {@code ThreadLocal} storage).
 */
public final class ObservabilityRunState {

    private final TravelRunScope scope;
    private final Consumer<String> progressSink;
    private final AtomicBoolean tasksMutated = new AtomicBoolean(false);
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
    private final AtomicReference<Runnable> preambleClearCallback = new AtomicReference<>();

    private final AtomicLong subagentRunSeq = new AtomicLong(0L);
    private final ConcurrentHashMap<String, SubagentRun> activeSubagentRuns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveToolCall> activeToolCalls = new ConcurrentHashMap<>();
    private final Set<String> dispatchedAgentsInRound = Collections.synchronizedSet(new LinkedHashSet<>());

    record SubagentRun(String runId, String agentName, Span span, long startNanos) {
    }

    record ActiveToolCall(Span span, long startNanos, String subagentRunId, boolean orchestratorControlTool) {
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

    String startSubagentRun(String agentInstanceKey, String agentName, Span span, long startNanos) {
        subagentActivity.set(true);
        String runId = "sub-" + subagentRunSeq.incrementAndGet();
        if (agentInstanceKey != null) {
            activeSubagentRuns.put(agentInstanceKey, new SubagentRun(runId, agentName, span, startNanos));
        }
        return runId;
    }

    String resolveSubagentRunId(String agentInstanceKey) {
        if (agentInstanceKey == null) {
            return "root";
        }
        SubagentRun run = activeSubagentRuns.get(agentInstanceKey);
        return run != null ? run.runId() : "root";
    }

    SubagentRun finishSubagentRun(String agentInstanceKey) {
        return agentInstanceKey == null ? null : activeSubagentRuns.remove(agentInstanceKey);
    }

    void putToolCall(String callId, Span span, long startNanos, String subagentRunId, boolean orchestratorControlTool) {
        if (callId == null) {
            return;
        }
        activeToolCalls.put(callId, new ActiveToolCall(span, startNanos, subagentRunId, orchestratorControlTool));
    }

    ActiveToolCall takeToolCall(String callId) {
        return callId == null ? null : activeToolCalls.remove(callId);
    }

    void closeDanglingToolSpans() {
        for (String key : activeToolCalls.keySet()) {
            ActiveToolCall entry = activeToolCalls.remove(key);
            if (entry != null && entry.span() != null) {
                entry.span().tag("success", "false");
                entry.span().end();
            }
        }
        for (String agentKey : activeSubagentRuns.keySet()) {
            SubagentRun run = activeSubagentRuns.remove(agentKey);
            if (run != null && run.span() != null) {
                run.span().tag("success", "false");
                run.span().end();
            }
        }
    }
}
