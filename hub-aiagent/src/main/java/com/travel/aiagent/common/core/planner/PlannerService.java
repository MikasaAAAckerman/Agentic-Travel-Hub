package com.travel.aiagent.common.core.planner;

import com.alibaba.fastjson.JSON;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.domain.PlanDetailVO;
import com.travel.aiagent.common.domain.prompt.SystemPrompt;
import com.travel.aiagent.common.memory.PlannerContextVO;
import com.travel.aiagent.common.memory.SubAgentReActContextVO;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.common.utils.AgentMDC;
import com.travel.common.constant.BizException;
import com.travel.common.constant.ServiceResponseTypeEnum;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 共享 Planner 服务 —— 被 v0（DualCoreReactEngine）和 v1（GraphReactEngine）共用。
 * 模型通过 plannerClient 角色注入，具体绑定哪个模型由 yml 的 agent-model.planner 决定。
 * 统一通过 {@link BeanOutputConverter} 手动解析模型原始输出，保留真实 {@code llmOutput} 与 token usage，
 * 并在发生 Jackson JSON 语法/映射异常时进行局部多轮纠偏重试，不消耗外层图的 {@code maxLoopTimes}。
 */
@Slf4j
@Service
public class PlannerService {

    /** JSON Schema 解析失败时在 Planner 内部局部对话纠偏的最大重试次数 */
    private static final int MAX_JSON_REPAIR_RETRIES = 2;

    private static final BeanOutputConverter<PlanDetailVO> PLAN_CONVERTER =
            new BeanOutputConverter<>(PlanDetailVO.class);

    @Resource
    private ChatClient plannerClient;

    @Resource
    private LlmCallLogService llmCallLogService;

    /**
     * v0/v2 使用：传入用户输入和历史上下文
     */
    public PlanDetailVO doTravelPlan(String userInput, String historyContext) {
        String userMessage = """
                这是用户当前的需求：%s，
                你之前的规划结果是：%s，
                请根据上述需求进行继续规划。
                """
                .formatted(userInput, historyContext);

        return executePlanWithJsonRepair(
                "Planner",
                "v0",
                SystemPrompt.TRAVEL_PLANNER_SYSTEM_PROMPT,
                userMessage,
                historyContext,
                false,
                false
        );
    }

    /**
     * 子 Agent 专用：不带 SUB_AGENT_CALL 的 Planner
     */
    public PlanDetailVO doSubAgentPlan(String userInput, String historyContext, String subAgentName) {
        String userMessage = """
                这是用户当前的需求：%s，
                你之前的规划结果是：%s，
                请根据上述需求进行继续规划。
                """
                .formatted(userInput, historyContext);

        return executePlanWithJsonRepair(
                subAgentName,
                "v3",
                SystemPrompt.TRAVEL_SUB_AGENT_PLANNER_SYSTEM_PROMPT,
                userMessage,
                historyContext,
                true,
                false
        );
    }

    /**
     * v3 子 Agent 专用：传入结构化的 ReAct 记忆（orchestratorPlan + 前几轮自我 plan/结论）。
     * 与 String 版（v0/v1/v2 用）区分，避免破坏旧版本调用。
     */
    public PlanDetailVO doSubAgentPlanReAct(SubAgentReActContextVO context, String subAgentName) {
        return doSubAgentPlanReAct(context, subAgentName, null);
    }

    /**
     * v3 子 Agent 带约束区块版本：System Prompt = 基础规则 + 本次下发的全局约束 + 回执要求。
     *
     * @param constraintBlock {@code ConstraintRenderer.render()} 的产物，可为空
     */
    public PlanDetailVO doSubAgentPlanReAct(SubAgentReActContextVO context, String subAgentName, String constraintBlock) {
        return doSubAgentPlanReAct(context, subAgentName, constraintBlock,
                constraintBlock != null && !constraintBlock.isBlank());
    }

    /**
     * @param requireReceipt 只有真的下发了全局约束才追加回执要求；
     *                       否则模型会对着不存在的约束编造裁决，反而制造幽灵回执
     */
    public PlanDetailVO doSubAgentPlanReAct(SubAgentReActContextVO context, String subAgentName,
                                            String constraintBlock, boolean requireReceipt) {
        return doSubAgentPlanReAct(context, subAgentName, null, constraintBlock, requireReceipt);
    }

    /**
     * 子 Agent ReAct 规划入口：支持由上游传入定制 SystemPrompt（为空则回退默认子 Planner 提示词）。
     */
    public PlanDetailVO doSubAgentPlanReAct(SubAgentReActContextVO context, String subAgentName,
                                            String customBasePrompt, String constraintBlock, boolean requireReceipt) {
        String systemPrompt = SystemPrompt.buildSubAgentSystemPrompt(customBasePrompt, constraintBlock, requireReceipt);
        String historyContext = JSON.toJSONString(context);
        String userMessage = """
                这是 orchestrator 给你下发的任务，以及你之前每一轮的自我规划与执行结果：

                %s

                请根据上述信息继续规划下一步任务。
                """.formatted(historyContext);

        return executePlanWithJsonRepair(
                subAgentName,
                "v3",
                systemPrompt,
                userMessage,
                historyContext,
                true,
                false
        );
    }

    /**
     * v3 Orchestrator 专用：传入结构化上下文
     * （PlannerContextVO：userProfile + historySummary + recentRounds + userInput + currentSubAgentResults）。
     * 与 String 版（v2 用）区分，避免破坏 v2 的调用。
     */
    public PlanDetailVO doOrchestratorAgentPlan(PlannerContextVO context, String systemPrompt) {
        if (StringUtils.isEmpty(systemPrompt)) {
            throw new BizException(ServiceResponseTypeEnum.BAD_REQUEST);
        }
        String historyContext = JSON.toJSONString(context);
        String userMessage = """
                这是结构化上下文（含用户需求、长期记忆、以及历史各轮对话记录）：

                %s

                请根据上述上下文继续规划下一步任务。
                """.formatted(historyContext);

        return executePlanWithJsonRepair(
                "OrchestratorGraphAgent",
                "v3",
                systemPrompt,
                userMessage,
                historyContext,
                false,
                true
        );
    }

    public PlanDetailVO doOrchestratorAgentPlan(String userInput, String historyContext, String systemPrompt) {
        if (StringUtils.isEmpty(systemPrompt)) {
            throw new BizException(ServiceResponseTypeEnum.BAD_REQUEST);
        }
        String userMessage = """
                这是用户当前的需求：%s，
                你之前的规划结果是：%s，
                请根据上述需求进行继续规划下一步任务。
                """
                .formatted(userInput, historyContext);

        return executePlanWithJsonRepair(
                "OrchestratorGraphAgent",
                "v3",
                systemPrompt,
                userMessage,
                historyContext,
                false,
                true
        );
    }

    /**
     * 统一执行 Planner 调用、原始文本留痕与 JSON Schema 局部多轮纠偏重试。
     */
    private PlanDetailVO executePlanWithJsonRepair(String agentName,
                                                   String version,
                                                   String systemPrompt,
                                                   String userMessage,
                                                   String historyContext,
                                                   boolean isSubAgent,
                                                   boolean recordSubAgentNameFromResult) {
        if (isSubAgent) {
            AgentMDC.setSubAgentName(agentName);
        }
        AgentMDC.setEventType(AgentEventType.PLANNER_INPUT.getType());
        AgentMDC.setPlannerInput(userMessage);
        String logPrefix = isSubAgent ? "[Planner-Sub] " + agentName : "[Planner]";
        log.info("{} 开始任务规划 | userMessage = {}", logPrefix, JSON.toJSONString(userMessage));

        long startTime = System.currentTimeMillis();
        boolean success = true;
        String errorMessage = null;
        PlanDetailVO result = null;
        String lastRawOutput = null;
        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;

        List<Message> conversation = new ArrayList<>();
        conversation.add(new UserMessage(userMessage + System.lineSeparator() + PLAN_CONVERTER.getFormat()));

        try {
            for (int attempt = 0; attempt <= MAX_JSON_REPAIR_RETRIES; attempt++) {
                ChatResponse chatResponse = plannerClient.prompt()
                        .system(systemPrompt)
                        .messages(conversation)
                        .call()
                        .chatResponse();

                if (chatResponse != null && chatResponse.getMetadata() != null
                        && chatResponse.getMetadata().getUsage() != null) {
                    Usage usage = chatResponse.getMetadata().getUsage();
                    if (usage.getPromptTokens() != null) {
                        totalPromptTokens += usage.getPromptTokens();
                    }
                    if (usage.getCompletionTokens() != null) {
                        totalCompletionTokens += usage.getCompletionTokens();
                    }
                }

                String rawOutput = extractRawContent(chatResponse);
                lastRawOutput = rawOutput;

                try {
                    result = parsePlanDetail(rawOutput);
                    break;
                } catch (RuntimeException parseEx) {
                    boolean canRetry = attempt < MAX_JSON_REPAIR_RETRIES && isJsonFormatError(parseEx, rawOutput);
                    if (!canRetry) {
                        throw parseEx;
                    }
                    String conciseError = extractRootCauseMessage(parseEx);
                    log.warn("{} 输出不符合 JSON Schema，触发局部纠偏重试 ({}/{}) | error = {} | rawOutput = {}",
                            logPrefix, attempt + 1, MAX_JSON_REPAIR_RETRIES, conciseError, rawOutput);
                    conversation.add(new AssistantMessage(rawOutput));
                    conversation.add(new UserMessage(buildJsonRepairInstruction(conciseError)));
                }
            }

            AgentMDC.setEventType(AgentEventType.PLANNER_OUTPUT.getType());
            AgentMDC.setPlannerAction(result.getAction());
            if (recordSubAgentNameFromResult) {
                AgentMDC.setSubAgentName(result.getSubAgentName());
            }
            AgentMDC.setPlannerOutput(JSON.toJSONString(result));
            log.info("{} 任务规划完成 | result = {} ", logPrefix, JSON.toJSONString(result));
        } catch (Exception e) {
            success = false;
            errorMessage = e.getMessage();
            log.error("{} 任务规划失败 | lastRawOutput = {}", logPrefix, lastRawOutput, e);
            throw e;
        } finally {
            long duration = System.currentTimeMillis() - startTime;
            String recordedOutput = lastRawOutput != null ? lastRawOutput : JSON.toJSONString(result);
            llmCallLogService.recordPlannerCall(
                    agentName,
                    version,
                    systemPrompt,
                    userMessage,
                    historyContext,
                    recordedOutput,
                    result,
                    duration,
                    success,
                    errorMessage,
                    totalPromptTokens,
                    totalCompletionTokens
            );
        }

        AgentMDC.clearContentContext();
        return result;
    }

    private static String extractRawContent(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    private static PlanDetailVO parsePlanDetail(String rawOutput) {
        if (rawOutput == null) {
            throw new IllegalStateException("Planner 模型未返回任何输出内容");
        }
        if (rawOutput.isBlank()) {
            throw new IllegalArgumentException("Planner 输出为空白文本，无法解析为 PlanDetailVO JSON");
        }
        PlanDetailVO parsed = PLAN_CONVERTER.convert(rawOutput);
        if (parsed == null) {
            throw new IllegalArgumentException("BeanOutputConverter 解析结果为 null");
        }
        return parsed;
    }

    private static boolean isJsonFormatError(Throwable ex, String rawOutput) {
        if (rawOutput == null) {
            return false;
        }
        if (rawOutput.isBlank() && ex instanceof IllegalArgumentException) {
            return true;
        }
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof JsonProcessingException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String extractRootCauseMessage(Throwable ex) {
        Throwable cur = ex;
        Throwable deepest = ex;
        while (cur != null) {
            if (cur instanceof JsonProcessingException) {
                return cur.getMessage();
            }
            deepest = cur;
            cur = cur.getCause();
        }
        return deepest != null && deepest.getMessage() != null ? deepest.getMessage() : String.valueOf(ex);
    }

    private static String buildJsonRepairInstruction(String errorMessage) {
        return """
                你刚刚的结论没有严格遵守 JSON 格式与 Schema 约束，解析失败。
                异常信息为：%s
                请根据异常提示修复括号闭合、字段名/字段类型或转义问题，严格按照系统提示词与 JSON Schema 重新输出单个合法的纯 JSON 对象（不要输出额外解释文字）。
                """.formatted(errorMessage);
    }

}
