package com.travel.aiagent.v6.hook;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.common.domain.LlmCallLog;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v6 大模型分步调用明细记录器：负责把 AgentScope {@code PreReasoningEvent} 与
 * {@code PostReasoningEvent} / {@code ErrorEvent} 中的真实提示词、工具出入参与 Token 消耗
 * 组装后写入 {@link LlmCallLogService}（对应 {@code llm_call_log} 表与 {@code LlmCallMetrics}）。
 */
@Slf4j
final class V6LlmCallRecorder {

    private static final String VERSION_V6 = "v6";
    private static final int MAX_CONTEXT_CHARS = 20_000;
    private static final int MAX_TRACE_ID_LEN = 64;
    private static final int MAX_AGENT_NAME_LEN = 64;
    private static final int MAX_MODEL_NAME_LEN = 32;

    /**
     * 单轮推理前抓取的输入快照，保证并行子专家各自隔离保存入参上下文。
     */
    record ReasoningSnapshot(
            int round,
            String callType,
            String agentName,
            String modelName,
            String systemPrompt,
            String userInput,
            String historyContext,
            String toolResultsJson
    ) {
    }

    private final LlmCallLogService llmCallLogService;

    V6LlmCallRecorder(LlmCallLogService llmCallLogService) {
        this.llmCallLogService = llmCallLogService;
    }

    boolean isEnabled() {
        return llmCallLogService != null;
    }

    /**
     * 在推理开始前抓取本轮真实输入上下文。
     */
    ReasoningSnapshot captureInput(int round,
                                   boolean isRoot,
                                   String agentName,
                                   String modelName,
                                   Msg systemMessage,
                                   List<Msg> inputMessages) {
        String callType = isRoot ? LlmCallLog.CallType.PLANNER : LlmCallLog.CallType.WORKER;
        String systemPrompt = extractSystemPrompt(systemMessage, inputMessages);
        List<Msg> nonSystem = filterNonSystemMessages(inputMessages);
        String userInput = extractUserInput(nonSystem, round);
        String historyContext = buildHistoryContext(nonSystem);
        String toolResultsJson = extractTrailingToolResultsJson(nonSystem);
        return new ReasoningSnapshot(
                round,
                callType,
                clipStrict(nonBlank(agentName, "unknown"), MAX_AGENT_NAME_LEN),
                clipStrict(nonBlank(modelName, "unknown"), MAX_MODEL_NAME_LEN),
                systemPrompt,
                clip(userInput, MAX_CONTEXT_CHARS),
                clip(historyContext, MAX_CONTEXT_CHARS),
                clip(toolResultsJson, MAX_CONTEXT_CHARS)
        );
    }

    /**
     * 推理成功结束后记录一条明细至 {@code llm_call_log}（fail-open，不阻断主流程）。
     */
    void recordSuccess(ReasoningSnapshot snapshot, Msg reasoningMsg, long durationMs) {
        if (llmCallLogService == null || snapshot == null) {
            return;
        }
        List<ToolUseBlock> toolUses = reasoningMsg != null
                ? reasoningMsg.getContentBlocks(ToolUseBlock.class)
                : List.of();
        List<String> toolNames = new ArrayList<>();
        String toolCallsJson = serializeToolCalls(toolUses, toolNames);
        String action = toolNames.isEmpty() ? "FINISH" : "TOOL_CALL";

        String rawText = reasoningMsg != null ? safe(reasoningMsg.getTextContent()) : "";
        String llmOutput = !rawText.isBlank()
                ? rawText
                : (toolNames.isEmpty() ? "" : "[工具调用] " + String.join(",", toolNames));

        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("round", snapshot.round());
        parsed.put("action", action);
        if (!toolNames.isEmpty()) {
            parsed.put("tools", toolNames);
        }

        ChatUsage usage = reasoningMsg != null ? reasoningMsg.getChatUsage() : null;
        int promptTokens = usage != null ? Math.max(0, usage.getInputTokens()) : 0;
        int completionTokens = usage != null ? Math.max(0, usage.getOutputTokens()) : 0;

        persistSafely(snapshot, llmOutput, JSON.toJSONString(parsed), toolCallsJson,
                Math.max(0L, durationMs), true, null, promptTokens, completionTokens);
    }

    /**
     * 推理阶段发生异常时补录一条失败明细。
     */
    void recordFailure(ReasoningSnapshot snapshot, Throwable error, long durationMs) {
        if (llmCallLogService == null || snapshot == null) {
            return;
        }
        String errorMessage = error != null ? nonBlank(error.getMessage(), error.getClass().getSimpleName()) : "未知推理异常";
        persistSafely(snapshot, null, null, null,
                Math.max(0L, durationMs), false, errorMessage, 0, 0);
    }

    private void persistSafely(ReasoningSnapshot snapshot,
                               String llmOutput,
                               String parsedOutput,
                               String toolCallsJson,
                               long durationMs,
                               boolean success,
                               String errorMessage,
                               int promptTokens,
                               int completionTokens) {
        try {
            llmCallLogService.recordCall(
                    snapshot.callType(),
                    snapshot.agentName(),
                    snapshot.modelName(),
                    VERSION_V6,
                    snapshot.systemPrompt(),
                    snapshot.userInput(),
                    snapshot.historyContext(),
                    llmOutput,
                    parsedOutput,
                    toolCallsJson,
                    snapshot.toolResultsJson(),
                    durationMs,
                    success,
                    errorMessage,
                    promptTokens,
                    completionTokens
            );
        } catch (Exception e) {
            // 明细表落库属于可观测增强，异常时降级打印日志，绝不拖垮主对话流
            log.warn("[V6-LlmCallLog] 写入 llm_call_log 失败 | agent={} | round={} | traceLen={}",
                    snapshot.agentName(), snapshot.round(), MAX_TRACE_ID_LEN, e);
        }
    }

    private static String extractSystemPrompt(Msg systemMessage, List<Msg> inputMessages) {
        if (systemMessage != null && systemMessage.getTextContent() != null
                && !systemMessage.getTextContent().isBlank()) {
            return clip(systemMessage.getTextContent(), MAX_CONTEXT_CHARS);
        }
        if (inputMessages != null) {
            for (Msg msg : inputMessages) {
                if (msg != null && msg.getRole() == MsgRole.SYSTEM && msg.getTextContent() != null) {
                    return clip(msg.getTextContent(), MAX_CONTEXT_CHARS);
                }
            }
        }
        return null;
    }

    private static List<Msg> filterNonSystemMessages(List<Msg> inputMessages) {
        if (inputMessages == null || inputMessages.isEmpty()) {
            return List.of();
        }
        List<Msg> filtered = new ArrayList<>(inputMessages.size());
        for (Msg msg : inputMessages) {
            if (msg != null && msg.getRole() != MsgRole.SYSTEM) {
                filtered.add(msg);
            }
        }
        return filtered;
    }

    private static String extractUserInput(List<Msg> messages, int round) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.USER && !safe(msg.getTextContent()).isBlank()) {
                return msg.getTextContent().trim();
            }
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            String summary = summarizeMsg(messages.get(i));
            if (!summary.isBlank()) {
                return summary;
            }
        }
        // 表结构要求 user_input NOT NULL，无消息时写占位摘要避免插入报错
        return "[推理输入 round=" + round + "]";
    }

    private static String buildHistoryContext(List<Msg> messages) {
        if (messages.size() <= 1) {
            return null;
        }
        List<Map<String, String>> entries = new ArrayList<>();
        // 跳过最后一条作为当前轮次主输入的消息，仅保留前置多轮对话与工具交互脉络
        for (int i = 0; i < messages.size() - 1; i++) {
            Msg msg = messages.get(i);
            Map<String, String> item = new LinkedHashMap<>();
            item.put("role", msg.getRole() != null ? msg.getRole().name() : "UNKNOWN");
            item.put("content", summarizeMsg(msg));
            entries.add(item);
        }
        return entries.isEmpty() ? null : JSON.toJSONString(entries);
    }

    /**
     * 提取紧邻本轮推理前的工具执行结果（紧跟在最近一条 ASSISTANT 消息之后的所有 TOOL 消息）。
     */
    private static String extractTrailingToolResultsJson(List<Msg> messages) {
        if (messages.isEmpty()) {
            return null;
        }
        int start = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).getRole() == MsgRole.ASSISTANT) {
                start = i + 1;
                break;
            }
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (int i = start; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            if (msg.getRole() != MsgRole.TOOL) {
                continue;
            }
            for (ToolResultBlock block : msg.getContentBlocks(ToolResultBlock.class)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", safe(block.getId()));
                item.put("name", safe(block.getName()));
                if (block.getState() != null) {
                    item.put("state", block.getState().name());
                }
                item.put("result", extractToolResultText(block));
                results.add(item);
            }
        }
        return results.isEmpty() ? null : JSON.toJSONString(results);
    }

    private static String serializeToolCalls(List<ToolUseBlock> toolUses, List<String> toolNames) {
        if (toolUses == null || toolUses.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> serialized = new ArrayList<>(toolUses.size());
        for (ToolUseBlock use : toolUses) {
            if (use == null) {
                continue;
            }
            String name = safe(use.getName());
            if (!name.isBlank()) {
                toolNames.add(name);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", safe(use.getId()));
            item.put("name", name);
            item.put("args", use.getInput() != null ? use.getInput() : Map.of());
            serialized.add(item);
        }
        return serialized.isEmpty() ? null : JSON.toJSONString(serialized);
    }

    private static String summarizeMsg(Msg msg) {
        String text = safe(msg.getTextContent()).trim();
        if (!text.isBlank()) {
            return text;
        }
        List<ToolUseBlock> uses = msg.getContentBlocks(ToolUseBlock.class);
        if (uses != null && !uses.isEmpty()) {
            List<String> names = uses.stream().map(ToolUseBlock::getName).toList();
            return "[tool_calls] " + String.join(",", names);
        }
        List<ToolResultBlock> results = msg.getContentBlocks(ToolResultBlock.class);
        if (results != null && !results.isEmpty()) {
            List<String> parts = new ArrayList<>(results.size());
            for (ToolResultBlock res : results) {
                parts.add(safe(res.getName()) + ": " + extractToolResultText(res));
            }
            return String.join("; ", parts);
        }
        return "";
    }

    private static String extractToolResultText(ToolResultBlock block) {
        if (block == null || block.getOutput() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock content : block.getOutput()) {
            if (content instanceof TextBlock tb && tb.getText() != null) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }

    private static String clip(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen) + "...(truncated " + text.length() + " chars)";
    }

    private static String clipStrict(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen);
    }

    private static String nonBlank(String value, String fallback) {
        return value != null && !value.isBlank() ? value.trim() : fallback;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
