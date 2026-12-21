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

import java.util.ArrayDeque;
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
    private static final int MAX_ITEM_CHARS = 4_000;
    private static final int MAX_TOOL_LABEL = 256;
    private static final int MAX_AGENT_NAME_LEN = 64;
    private static final int MAX_MODEL_NAME_LEN = 32;

    /**
     * 单轮推理前抓取的输入快照，保证并行子专家各自隔离保存入参上下文。
     */
    record ReasoningSnapshot(
            int round,
            String runId,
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
                                   String runId,
                                   String agentName,
                                   String modelName,
                                   Msg systemMessage,
                                   List<Msg> inputMessages) {
        String callType = "root".equals(runId) ? LlmCallLog.CallType.PLANNER : LlmCallLog.CallType.WORKER;
        String systemPrompt = extractSystemPrompt(systemMessage, inputMessages);
        List<Msg> nonSystem = filterNonSystemMessages(inputMessages);
        // 仅切分日志快照，绝不修改框架传入的消息和工具参数。
        int toolStart = nonSystem.size();
        while (toolStart > 0 && nonSystem.get(toolStart - 1).getRole() == MsgRole.TOOL) {
            toolStart--;
        }
        int userIndex = findUserInput(nonSystem, toolStart);
        String userInput = userIndex < 0 ? "[推理输入 round=" + round + "]"
                : summarizeMsg(nonSystem.get(userIndex));
        return new ReasoningSnapshot(
                round,
                runId,
                callType,
                clipStrict(nonBlank(agentName, "unknown"), MAX_AGENT_NAME_LEN),
                clipStrict(nonBlank(modelName, "unknown"), MAX_MODEL_NAME_LEN),
                systemPrompt,
                clip(userInput, MAX_CONTEXT_CHARS),
                buildHistoryContext(nonSystem, userIndex, toolStart),
                extractTrailingToolResultsJson(nonSystem, toolStart)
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
        parsed.put("runId", snapshot.runId());
        parsed.put("action", action);
        if (!toolNames.isEmpty()) {
            parsed.put("tools", toolNames);
        }

        ChatUsage usage = reasoningMsg != null ? reasoningMsg.getChatUsage() : null;
        parsed.put("usageAvailable", usage != null);
        int promptTokens = usage != null ? Math.max(0, usage.getInputTokens()) : 0;
        int completionTokens = usage != null ? Math.max(0, usage.getOutputTokens()) : 0;

        persistSafely(snapshot, clip(llmOutput, MAX_CONTEXT_CHARS), JSON.toJSONString(parsed), toolCallsJson,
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
        String parsed = JSON.toJSONString(Map.of("round", snapshot.round(), "runId", snapshot.runId(), "usageAvailable", false));
        persistSafely(snapshot, null, parsed, null,
                Math.max(0L, durationMs), false, clip(errorMessage, MAX_CONTEXT_CHARS), 0, 0);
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
                    completionTokens,
                    LlmCallLogService.TokenAccountingPolicy.PROVIDER_ONLY
            );
        } catch (Exception e) {
            // 明细表落库属于可观测增强，异常时降级打印日志，绝不拖垮主对话流
            log.warn("[V6-LlmCallLog] 写入 llm_call_log 失败 | agent={} | round={}",
                    snapshot.agentName(), snapshot.round(), e);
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

    private static int findUserInput(List<Msg> messages, int end) {
        for (int i = end - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg.getRole() == MsgRole.USER && !safe(msg.getTextContent()).isBlank()) {
                return i;
            }
        }
        // 延续没有 USER 时的摘要兜底，但不把尾部工具结果当成用户请求。
        for (int i = end - 1; i >= 0; i--) {
            if (!summarizeMsg(messages.get(i)).isBlank()) {
                return i;
            }
        }
        return -1;
    }

    private static String buildHistoryContext(List<Msg> messages, int userIndex, int end) {
        JsonEntries entries = new JsonEntries();
        // 从最近消息开始分配预算，按位置排除本次输入，保留历史中内容相同的提问。
        for (int i = end - 1; i >= 0; i--) {
            if (i == userIndex) {
                continue;
            }
            Msg msg = messages.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", msg.getRole() != null ? msg.getRole().name() : "UNKNOWN");
            item.put("content", clip(summarizeMsg(msg), MAX_ITEM_CHARS));
            if (!entries.add(item, true)) {
                break;
            }
        }
        return entries.json();
    }

    /** 仅提取末尾连续的工具返回，之前轮次的工具消息仍属历史。 */
    private static String extractTrailingToolResultsJson(List<Msg> messages, int start) {
        JsonEntries results = new JsonEntries();
        for (int i = start; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            List<ToolResultBlock> blocks = msg.getContentBlocks(ToolResultBlock.class);
            if (blocks.isEmpty()) {
                if (!results.add(Map.of("result", clip(summarizeMsg(msg), MAX_ITEM_CHARS)), false)) {
                    break;
                }
                continue;
            }
            for (ToolResultBlock block : blocks) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", clip(safe(block.getId()), MAX_TOOL_LABEL));
                item.put("name", clip(safe(block.getName()), MAX_TOOL_LABEL));
                if (block.getState() != null) {
                    item.put("state", block.getState().name());
                }
                item.put("result", clip(extractToolResultText(block), MAX_ITEM_CHARS));
                if (!results.add(item, false)) {
                    return results.json();
                }
            }
        }
        return results.json();
    }

    private static String serializeToolCalls(List<ToolUseBlock> toolUses, List<String> toolNames) {
        if (toolUses == null || toolUses.isEmpty()) {
            return null;
        }
        JsonEntries serialized = new JsonEntries();
        for (ToolUseBlock use : toolUses) {
            if (use == null) {
                continue;
            }
            String name = clip(safe(use.getName()), MAX_TOOL_LABEL);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", clip(safe(use.getId()), MAX_TOOL_LABEL));
            item.put("name", name);
            Object args = use.getInput() != null ? use.getInput() : Map.of();
            String argsJson = JSON.toJSONString(args);
            // 嵌套参数超限时保留有明确标识的预览对象，避免将半截 JSON 当作原始参数。
            item.put("args", argsJson.length() <= MAX_ITEM_CHARS ? args
                    : Map.of("truncated", true, "preview", clip(argsJson, MAX_ITEM_CHARS)));
            if (!serialized.add(item, false)) {
                break;
            }
            if (!name.isBlank()) {
                toolNames.add(name);
            }
        }
        return serialized.json();
    }

    /** 按转义后的实际字符数计费，包含方括号和逗号，只拼接完整的 JSON 条目。 */
    private static final class JsonEntries {
        private final ArrayDeque<String> entries = new ArrayDeque<>();
        private int remaining = MAX_CONTEXT_CHARS - 2;

        boolean add(Map<String, Object> item, boolean prepend) {
            String json = JSON.toJSONString(item);
            // 控制字符转义后最多膨胀六倍；极端情况下缩减单项正文，仍保留元数据。
            if (json.length() > MAX_CONTEXT_CHARS - 2) {
                for (String key : List.of("content", "result")) {
                    if (item.get(key) instanceof String text) {
                        Map<String, Object> compact = new LinkedHashMap<>(item);
                        compact.put(key, clip(text, MAX_ITEM_CHARS / 2));
                        compact.put("truncated", true);
                        json = JSON.toJSONString(compact);
                        break;
                    }
                }
            }
            int cost = json.length() + (entries.isEmpty() ? 0 : 1);
            if (cost > remaining) {
                return false;
            }
            remaining -= cost;
            if (prepend) {
                entries.addFirst(json);
            } else {
                entries.addLast(json);
            }
            return true;
        }

        String json() {
            return entries.isEmpty() ? null : "[" + String.join(",", entries) + "]";
        }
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
        String suffix = "...(truncated " + text.length() + " chars)";
        return clipStrict(text, maxLen - suffix.length()) + suffix;
    }

    private static String clipStrict(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(maxLen - 1)) ? maxLen - 1 : maxLen;
        return text.substring(0, end);
    }

    private static String nonBlank(String value, String fallback) {
        return value != null && !value.isBlank() ? value.trim() : fallback;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
