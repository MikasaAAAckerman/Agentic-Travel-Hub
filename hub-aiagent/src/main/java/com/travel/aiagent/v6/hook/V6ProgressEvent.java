package com.travel.aiagent.v6.hook;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Structured SSE progress payload emitted by v6 {@link ObservabilityHook}
 * so the frontend can render a grouped, semantic Orchestrator -> Subagent -> Tool tree
 * without colliding with streamed Markdown text.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record V6ProgressEvent(
        String type,
        String runId,
        String callId,
        String agent,
        List<String> agents,
        String task,
        String tool,
        String label,
        String detail,
        String verb,
        Boolean success,
        Long durationMs,
        Integer round
) {

    public static final String PREFIX = "__V6_EVENT__:";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static V6ProgressEvent dispatch(int round, List<String> agents) {
        return new V6ProgressEvent(
                "dispatch",
                "root",
                null,
                null,
                List.copyOf(agents),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                round
        );
    }

    public static V6ProgressEvent subagentStart(String runId, String agent, String task) {
        return new V6ProgressEvent(
                "subagent_start",
                runId,
                null,
                agent,
                null,
                task,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    public static V6ProgressEvent subagentDone(String runId, String agent, boolean success, long durationMs) {
        return new V6ProgressEvent(
                "subagent_done",
                runId,
                null,
                agent,
                null,
                null,
                null,
                null,
                null,
                null,
                success,
                durationMs,
                null
        );
    }

    public static V6ProgressEvent toolStart(String runId,
                                            String callId,
                                            String agent,
                                            String tool,
                                            String label,
                                            String detail,
                                            String verb) {
        return new V6ProgressEvent(
                "tool_start",
                runId,
                callId,
                agent,
                null,
                null,
                tool,
                label,
                detail,
                verb,
                null,
                null,
                null
        );
    }

    public static V6ProgressEvent toolDone(String runId,
                                           String callId,
                                           String agent,
                                           String tool,
                                           boolean success,
                                           long durationMs) {
        return new V6ProgressEvent(
                "tool_done",
                runId,
                callId,
                agent,
                null,
                null,
                tool,
                null,
                null,
                null,
                success,
                durationMs,
                null
        );
    }

    public static V6ProgressEvent clearPreamble() {
        return new V6ProgressEvent(
                "clear_preamble",
                "root",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    public static V6ProgressEvent rootThinking(int round) {
        return new V6ProgressEvent(
                "root_thinking",
                "root",
                null,
                null,
                null,
                null,
                null,
                "红豆总控正在汇总专家结果，编排最终方案…",
                null,
                null,
                null,
                null,
                round
        );
    }

    public String toSsePayload() {
        try {
            return PREFIX + MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize V6ProgressEvent", e);
        }
    }

    public static V6ProgressEvent parse(String ssePayload) {
        if (ssePayload == null || !ssePayload.startsWith(PREFIX)) {
            return null;
        }
        String json = ssePayload.substring(PREFIX.length()).trim();
        try {
            return MAPPER.readValue(json, V6ProgressEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid V6ProgressEvent payload: " + ssePayload, e);
        }
    }
}
