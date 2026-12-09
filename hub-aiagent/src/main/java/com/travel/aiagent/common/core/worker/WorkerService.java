package com.travel.aiagent.common.core.worker;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.domain.PlanDetailVO;
import com.travel.aiagent.common.domain.WorkDetailVO;
import com.travel.aiagent.common.domain.prompt.SystemPrompt;
import com.travel.aiagent.common.utils.AgentMDC;
import com.travel.aiagent.common.core.rag.ToolRagChannel;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.common.utils.SpringAIDocumentUtils;
import com.travel.hubtools.tool.common.IAgentTool;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.rag.Query;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 共享 Worker 服务 —— 被 v0 / v1 / v2 / v3 共用。
 * 模型通过 workerClient 角色注入，具体绑定哪个模型由 yml 的 agent-model.worker 决定。
 */
@Service
@Slf4j
public class WorkerService {

    @Resource(name = "parallelToolExecutor") // ⚠️ 必须通过名字指定，别拿错了喵！
    private Executor parallelThreadPool;

    private final ChatClient workerClient;
    private final ToolRagChannel toolRagChannel;
    private final LlmCallLogService llmCallLogService;

    /**
     * toolName → ToolCallback 映射表（全局 RAG 域工具）
     */
    private final Map<String, ToolCallback> globalToolRegistry = new HashMap<>();

    /**
     * fixedToolGroup → 该分组允许的专属 ToolCallback 集合（绕过全局 RAG，互不污染）
     */
    private final Map<String, Map<String, ToolCallback>> fixedToolGroups = new HashMap<>();

    public WorkerService(
            @Qualifier("workerClient") ChatClient workerClient,
            ToolRagChannel toolRagChannel,
            LlmCallLogService llmCallLogService,
            List<IAgentTool> allAgentTools) {
        this(workerClient, toolRagChannel, llmCallLogService, allAgentTools, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WorkerService(
            @Qualifier("workerClient") ChatClient workerClient,
            ToolRagChannel toolRagChannel,
            LlmCallLogService llmCallLogService,
            List<IAgentTool> allAgentTools,
            ObjectProvider<List<FixedToolProvider>> fixedToolProviders) {
        log.info("[Worker] 初始化 WorkerService | ragChannel={}", toolRagChannel.getChannelName());
        this.workerClient = workerClient;
        this.toolRagChannel = toolRagChannel;
        this.llmCallLogService = llmCallLogService;
        if (allAgentTools != null) {
            for (IAgentTool toolBean : allAgentTools) {
                ToolCallback[] callbacks = ToolCallbacks.from(toolBean);
                for (ToolCallback cb : callbacks) {
                    globalToolRegistry.put(cb.getToolDefinition().name(), cb);
                }
            }
        }
        List<FixedToolProvider> providers = fixedToolProviders != null ? fixedToolProviders.getIfAvailable(List::of) : List.of();
        for (FixedToolProvider provider : providers) {
            Map<String, ToolCallback> groupMap = new LinkedHashMap<>();
            for (ToolCallback cb : ToolCallbacks.from(provider.toolBean())) {
                groupMap.put(cb.getToolDefinition().name(), cb);
            }
            fixedToolGroups.put(provider.groupName(), groupMap);
            log.info("[Worker] 注册固定工具组 | group={} | tools={}", provider.groupName(), groupMap.keySet());
        }
        log.info("[Worker] 工具注册完成 | totalGlobalTools={} | fixedGroups={}", globalToolRegistry.size(), fixedToolGroups.keySet());
    }

    /**
     * RAG 增强模式：知识库检索 → 注入 Tool → 真实调用
     */
    public WorkDetailVO doWorkWithRag(PlanDetailVO planDetailVO) {
        AgentMDC.setEventType(AgentEventType.WORKER_INPUT.getType());
        AgentMDC.setPlannerInput(planDetailVO.getPlanDetail());
        log.info("[Worker] doWorkWithRag启动 | plan={}", JSON.toJSONString(planDetailVO));

        Query query = new Query(planDetailVO.getPlanDetail());
        List<Document> toolDocumentList = toolRagChannel.retrieve(query);
        List<String> toolBeanList = SpringAIDocumentUtils.getToolBeanList(toolDocumentList, SpringAIDocumentUtils.TOOL_NAME_PATTERN);
        Set<ToolCallback> selectedCallbacks = new HashSet<>();
        for (String toolName : toolBeanList) {
            ToolCallback cb = globalToolRegistry.get(toolName);
            if (cb != null) {
                selectedCallbacks.add(cb);
            } else {
                log.warn("[Worker] 知识库检索到工具但未注册 | toolName={}", toolName);
            }
        }

        AgentMDC.setToolNames(String.join(",", toolBeanList));
        AgentMDC.setEventType(AgentEventType.TOOL_DETAIL.getType());
        log.info("[Worker] RAG检索完成 | matchedTools={} | toolNames={}", selectedCallbacks.size(), toolBeanList);

        String workerPrompt = String.format("""
                        你是负责执行工具调用的 Worker 节点。
                        需要执行的计划是：【%s】，
                        需要调用的工具是：【%s】，
                        请你立刻调用现有工具，执行当前计划并将结果总结为一段简短、包含核心信息的自然语言汇报。
                        你必须通过底层框架真实触发工具调用，绝对不允许捏造工具的执行结果。

                        【工具执行失败处理规则】
                        如果工具返回了以下任何异常结果，你必须在汇报中明确说明"工具执行失败"，并附上失败原因：
                        1. 返回内容包含"抱歉"、"失败"、"无法获取"、"错误"、"异常"等关键词
                        2. 返回内容为空或无实际数据
                        3. 返回内容包含 QPS 限制、访问限制、超时等提示
                        示例："工具执行失败：高德地图 API 返回 QPS 超限，无法获取实时数据。建议 Planner 跳过此步骤，改用其他信息源。"
                        """,
                planDetailVO.getPlanDetail(),
                JSON.toJSONString(toolBeanList)
        );
        log.info("[Worker] 构建 RAG Worker Prompt -> {} ", workerPrompt);

        long startTime = System.currentTimeMillis();
        boolean success = true;
        String errorMessage = null;
        String finalAnswer = null;

        try {
            ChatResponse chatResponse = workerClient.prompt()
                    .system(SystemPrompt.TRAVEL_WORKER_SYSTEM_PROMPT)
                    .user(workerPrompt)
                    .toolCallbacks(selectedCallbacks.toArray(new ToolCallback[0]))
                    .call()
                    .chatResponse();
            finalAnswer = chatResponse.getResult().getOutput().getText();

            WorkDetailVO workDetailVO = new WorkDetailVO(true, finalAnswer);

            AgentMDC.setEventType(AgentEventType.WORKER_OUTPUT.getType());
            AgentMDC.setWorkerConclusion(finalAnswer);
            log.info("[Worker] RAG任务执行完成 | success={} | conclusion={}", workDetailVO.isSuccess(), finalAnswer);

            // 记录日志
            long duration = System.currentTimeMillis() - startTime;
            llmCallLogService.recordWorkerCall(
                    "Worker",
                    "v3",
                    SystemPrompt.TRAVEL_WORKER_SYSTEM_PROMPT,
                    workerPrompt,
                    finalAnswer,
                    JSON.toJSONString(toolBeanList),
                    null,  // TODO: 记录工具执行结果
                    duration,
                    true,
                    null,
                    promptTokensOf(chatResponse),
                    completionTokensOf(chatResponse)
            );

            AgentMDC.clearContentContext();
            return workDetailVO;
        } catch (Exception e) {
            success = false;
            errorMessage = e.getMessage();
            log.error("[Worker] RAG任务执行失败", e);

            // 记录失败日志
            long duration = System.currentTimeMillis() - startTime;
            llmCallLogService.recordWorkerCall(
                    "Worker",
                    "v3",
                    SystemPrompt.TRAVEL_WORKER_SYSTEM_PROMPT,
                    workerPrompt,
                    null,
                    JSON.toJSONString(toolBeanList),
                    null,
                    duration,
                    false,
                    errorMessage,
                    0, 0   // 失败路径拿不到 response，交给估算
            );

            throw e;
        }
    }


    /**
     * 多工具并发执行的doWorkWithRag
     */


    public WorkDetailVO doWorkWithRagParallel(PlanDetailVO planDetailVO) {
        return doWorkWithRagParallel(planDetailVO, Map.of());
    }

    /**
     * @param toolContextValues 调用方显式传入的身份，至少应含 userId / sessionId。空 map 表示旧入口没有身份。
     */
    public WorkDetailVO doWorkWithRagParallel(PlanDetailVO planDetailVO, Map<String, Object> toolContextValues) {
        return executeWork(planDetailVO, null, null, toolContextValues);
    }

    /**
     * 统一 Worker 执行引擎（支持上游自定义 SystemPrompt + 固定工具组隔离 / 全局 RAG 双模式）。
     *
     * @param planDetailVO         待执行的子步骤计划
     * @param systemPromptOverride 上游传入的 Worker SystemPrompt；为空时使用 {@link SystemPrompt#TRAVEL_WORKER_SYSTEM_PROMPT}
     * @param fixedToolGroup       专属固定工具组名；非空时跳过全局 RAG 检索并严格限定只可调用该组内工具
     * @param toolContextValues    显式透传给工具的身份上下文（userId / sessionId / chatId / traceId）
     */
    public WorkDetailVO executeWork(PlanDetailVO planDetailVO,
                                    String systemPromptOverride,
                                    String fixedToolGroup,
                                    Map<String, Object> toolContextValues) {
        final Map<String, Object> contextMap = toolContextValues == null ? Map.of() : toolContextValues;
        final ToolContext toolContext = new ToolContext(contextMap);

        AgentMDC.setEventType(AgentEventType.WORKER_INPUT.getType());
        AgentMDC.setPlannerInput(planDetailVO.getPlanDetail());
        log.info("[Worker] executeWork 启动 | fixedToolGroup={} | plan={}", fixedToolGroup, JSON.toJSONString(planDetailVO));
        if (planDetailVO.getPlanDetail() == null) {
            return new WorkDetailVO(false, "计划为空，无法执行计划，请重新规划当前步骤的计划吧");
        }

        final Map<String, ToolCallback> activeToolLookup;
        final List<String> activeToolNames;
        if (fixedToolGroup != null && !fixedToolGroup.isBlank()) {
            Map<String, ToolCallback> groupMap = fixedToolGroups.get(fixedToolGroup);
            if (groupMap == null || groupMap.isEmpty()) {
                log.error("[Worker] 固定工具组未注册或为空 | fixedToolGroup={}", fixedToolGroup);
                return new WorkDetailVO(false, "工具组未注册：" + fixedToolGroup);
            }
            activeToolLookup = groupMap;
            activeToolNames = new ArrayList<>(groupMap.keySet());
            AgentMDC.setToolNames(String.join(",", activeToolNames));
            AgentMDC.setEventType(AgentEventType.TOOL_DETAIL.getType());
            log.info("[Worker] 跳过RAG，使用固定工具组 | group={} | tools={}", fixedToolGroup, activeToolNames);
        } else {
            Query query = new Query(planDetailVO.getPlanDetail());
            List<Document> toolDocumentList = toolRagChannel.retrieve(query);
            List<String> toolBeanList = SpringAIDocumentUtils.getToolBeanList(toolDocumentList, SpringAIDocumentUtils.TOOL_NAME_PATTERN);
            Map<String, ToolCallback> matchedMap = new LinkedHashMap<>();
            for (String toolName : toolBeanList) {
                ToolCallback cb = globalToolRegistry.get(toolName);
                if (cb != null) {
                    matchedMap.put(toolName, cb);
                } else {
                    log.warn("[Worker] 知识库检索到工具但未注册 | toolName={}", toolName);
                }
            }
            activeToolLookup = matchedMap;
            activeToolNames = toolBeanList;
            AgentMDC.setToolNames(String.join(",", toolBeanList));
            AgentMDC.setEventType(AgentEventType.TOOL_DETAIL.getType());
            log.info("[Worker] RAG检索完成 | matchedTools={} | toolNames={}", matchedMap.size(), toolBeanList);
        }

        String effectiveSystemPrompt = (systemPromptOverride != null && !systemPromptOverride.isBlank())
                ? systemPromptOverride
                : SystemPrompt.TRAVEL_WORKER_SYSTEM_PROMPT;

        // 固定工具模式下若有当前轮次 chatId，补充到用户指令中供诸如 `chat_id < 当前轮` 场景使用
        String workerUserPrompt = "执行计划：" + planDetailVO.getPlanDetail();
        if (fixedToolGroup != null && !fixedToolGroup.isBlank() && contextMap.get("chatId") != null) {
            workerUserPrompt += "\n[系统上下文：当前对话轮次 chat_id = " + contextMap.get("chatId") + "]";
        }

        // 关闭工具自动执行，统一由并行池调度 + 透传 ToolContext
        ChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(new ArrayList<>(activeToolLookup.values()))
                .internalToolExecutionEnabled(false)
                .build();

        ChatResponse chatResponse = workerClient.prompt()
                .system(effectiveSystemPrompt)
                .user(workerUserPrompt)
                .options(chatOptions)
                .call()
                .chatResponse();

        // 拿到消息体，重点关注里面的Tool
        AssistantMessage assistantMessage = chatResponse.getResult().getOutput();

        log.info(" assistantMessage -> {}", JSON.toJSONString(assistantMessage));

        if (assistantMessage.getToolCalls() != null && !assistantMessage.getToolCalls().isEmpty()) {
            log.info(" 发现 {} 个工具调用，开启并发工具执行 ", assistantMessage.getToolCalls().size());

            List<CompletableFuture<ToolResponseMessage.ToolResponse>> futures = assistantMessage.getToolCalls().stream()
                    .map(toolCall -> CompletableFuture.supplyAsync(() -> {
                        ToolCallback cb = activeToolLookup.get(toolCall.name());
                        if (cb == null) {
                            log.warn("[Worker-并发] 工具未在本次允许集合中 | name={}", toolCall.name());
                            return new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), "工具未注册或无权限调用");
                        }
                        try {
                            log.info("[Worker-并发] 开始调用工具 | name={} | args={}", toolCall.name(), toolCall.arguments());
                            String result = cb.call(toolCall.arguments(), toolContext);
                            AgentMDC.setEventType(AgentEventType.TOOL_FINISH.getType());
                            log.info("[Worker-并发] 工具调用完成 | name={} | resultLength={}", toolCall.name(), result != null ? result.length() : 0);
                            return new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), result);
                        } catch (Exception e) {
                            log.error("[Worker-并发] 工具执行异常 | name={}", toolCall.name(), e);
                            return new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), "工具异常：" + e.getMessage());
                        }
                    }, parallelThreadPool))
                    .toList();

            // 全员集合！60s 超时兜底，单个卡死不拖死全图
            List<ToolResponseMessage.ToolResponse> results = futures.stream()
                    .map(f -> {
                        try {
                            return f.get(60, TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            log.error("[Worker-并发] 工具执行超时(60s)");
                            return new ToolResponseMessage.ToolResponse("timeout", "unknown", "工具执行超时(60s)");
                        } catch (Exception e) {
                            log.error("[Worker-并发] 工具get异常", e);
                            return new ToolResponseMessage.ToolResponse("error", "unknown", "工具异常：" + e.getMessage());
                        }
                    })
                    .collect(Collectors.toList());

            boolean anyToolSucceeded = results.stream()
                    .anyMatch(r -> !isToolResultFailed(r.responseData()));

            // 汇总推理（不带 toolCallbacks，告诉 Qwen 只总结别调工具）
            ChatOptions summaryOptions = ToolCallingChatOptions.builder()
                    .internalToolExecutionEnabled(false)
                    .build();
            List<Message> messages = List.of(
                    new UserMessage(workerUserPrompt),
                    assistantMessage,
                    ToolResponseMessage.builder()
                            .responses(results)
                            .build()
            );
            log.info("[Worker] 开始进行finalResult总结 | message={}", JSON.toJSON(JSON.toJSONString(messages)));
            long summaryStart = System.currentTimeMillis();
            ChatResponse finalResponse = workerClient.prompt()
                    .system(SystemPrompt.WORKER_SUMMARY_SYSTEM_PROMPT)
                    .messages(messages)
                    .options(summaryOptions)
                    .call()
                    .chatResponse();
            long summaryDuration = System.currentTimeMillis() - summaryStart;

            String finalAnswer = finalResponse.getResult().getOutput().getText();
            WorkDetailVO workDetailVO = new WorkDetailVO(anyToolSucceeded, finalAnswer);

            llmCallLogService.recordWorkerCall(
                    fixedToolGroup != null && !fixedToolGroup.isBlank() ? fixedToolGroup + "-Worker" : "Worker",
                    "v3",
                    effectiveSystemPrompt,
                    workerUserPrompt,
                    finalAnswer,
                    JSON.toJSONString(assistantMessage.getToolCalls()),
                    JSON.toJSONString(results),
                    summaryDuration,
                    true,
                    null,
                    promptTokensOf(finalResponse),
                    completionTokensOf(finalResponse)
            );

            AgentMDC.setEventType(AgentEventType.WORKER_OUTPUT.getType());
            AgentMDC.setWorkerConclusion(finalAnswer);
            log.info("[Worker] 执行完成 | success={} | conclusion={}", workDetailVO.isSuccess(), finalAnswer);

            AgentMDC.clearContentContext();
            return workDetailVO;
        }

        // 无工具调用时直接返回 LLM 回复并记日志
        String directAnswer = assistantMessage.getText();
        llmCallLogService.recordWorkerCall(
                fixedToolGroup != null && !fixedToolGroup.isBlank() ? fixedToolGroup + "-Worker" : "Worker",
                "v3",
                effectiveSystemPrompt,
                workerUserPrompt,
                directAnswer,
                "[]",
                "[]",
                0L,
                true,
                null,
                promptTokensOf(chatResponse),
                completionTokensOf(chatResponse)
        );
        AgentMDC.setEventType(AgentEventType.WORKER_OUTPUT.getType());
        AgentMDC.setWorkerConclusion(directAnswer);
        log.info("[Worker] 无工具调用，直接返回LLM回复 | conclusion={}", directAnswer);
        AgentMDC.clearContentContext();
        return new WorkDetailVO(true, directAnswer);
    }

    // ═══════════════════════════════════════════════════════════
    // C：工具失败信号硬化
    // 工具返回失败文本/空结果时，判定为失败（不再靠 prompt 关键词让 LLM 自己猜）
    // ═══════════════════════════════════════════════════════════

    /** 工具失败信号关键词（覆盖 Tavily「搜索失败，未能获取到结果」等兜底文案与 SQL 安全拒绝） */
    private static final List<String> TOOL_FAILURE_KEYWORDS = List.of(
            "搜索失败", "未能获取", "无法获取", "工具异常", "工具未注册", "工具执行超时",
            "查询被拒绝", "替换失败", "改状态失败", "删除失败",
            "QPS", "访问限制", "抱歉", "超时", "未找到", "无结果", "失败", "错误"
    );

    /**
     * 判断工具返回结果是否为失败（空结果也算失败）。
     */
    private static boolean isToolResultFailed(String result) {
        if (result == null || result.isBlank()) {
            return true;
        }
        for (String keyword : TOOL_FAILURE_KEYWORDS) {
            if (result.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    // ═══════════════════════════════════════════════════════════
    // Token usage 提取（拿不到就返回 0，由 LlmCallLogService 估算兜底）
    // ═══════════════════════════════════════════════════════════

    private static int promptTokensOf(ChatResponse response) {
        Usage usage = usageOf(response);
        return usage == null || usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
    }

    private static int completionTokensOf(ChatResponse response) {
        Usage usage = usageOf(response);
        return usage == null || usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
    }

    private static Usage usageOf(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return null;
        }
        return response.getMetadata().getUsage();
    }
}
