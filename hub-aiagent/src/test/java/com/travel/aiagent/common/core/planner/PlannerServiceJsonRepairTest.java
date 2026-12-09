package com.travel.aiagent.common.core.planner;

import com.travel.aiagent.common.advisor.MyChatModelCallAdvisor;
import com.travel.aiagent.common.domain.PlanDetailVO;
import com.travel.aiagent.common.memory.SubAgentReActContextVO;
import com.travel.aiagent.common.service.LlmCallLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PlannerService} 结构化输出手动解析、真实 {@code llmOutput} 留痕与 JSON 局部纠偏重试单测。
 */
@DisplayName("单测：PlannerService 原始输出留痕与 JSON Schema 局部纠偏重试")
class PlannerServiceJsonRepairTest {

    private ChatModel mockChatModel;
    private LlmCallLogService mockLogService;
    private PlannerService plannerService;

    @BeforeEach
    void setUp() {
        mockChatModel = mock(ChatModel.class);
        mockLogService = mock(LlmCallLogService.class);
        ChatClient plannerClient = ChatClient.builder(mockChatModel)
                .defaultAdvisors(new MyChatModelCallAdvisor(mockChatModel))
                .build();

        plannerService = new PlannerService();
        ReflectionTestUtils.setField(plannerService, "plannerClient", plannerClient);
        ReflectionTestUtils.setField(plannerService, "llmCallLogService", mockLogService);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    private static ChatResponse textResponse(String rawText, int promptTokens, int completionTokens) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(rawText))),
                ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(promptTokens, completionTokens))
                        .build()
        );
    }

    @Test
    @DisplayName("首次即返回合法 JSON 时：一次成功且记录真实原始输出与 usage token")
    void succeedsOnFirstAttemptAndLogsRawOutputAndUsage() {
        String validJson = """
                {
                  "thought": "先查询景点天气",
                  "action": "TOOL_CALL",
                  "toolDescription": "查询广州天气",
                  "conclusion": "",
                  "planDetail": "查询广州未来三天天气",
                  "subAgentName": ""
                }
                """;
        List<Prompt> capturedPrompts = new ArrayList<>();
        when(mockChatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            capturedPrompts.add(inv.getArgument(0));
            return textResponse(validJson, 120, 45);
        });

        PlanDetailVO result = plannerService.doOrchestratorAgentPlan("去广州玩", "无", "SYSTEM");

        assertThat(result.getAction()).isEqualTo("TOOL_CALL");
        assertThat(result.getToolDescription()).isEqualTo("查询广州天气");
        verify(mockChatModel, times(1)).call(any(Prompt.class));
        assertThat(capturedPrompts).hasSize(1);
        assertThat(capturedPrompts.get(0).getUserMessage().getText()).contains("JSON");

        verify(mockLogService).recordPlannerCall(
                eq("OrchestratorGraphAgent"),
                eq("v3"),
                eq("SYSTEM"),
                anyString(),
                eq("无"),
                eq(validJson),
                eq(result),
                anyLong(),
                eq(true),
                isNull(),
                eq(120),
                eq(45)
        );
    }

    @Test
    @DisplayName("首次输出括号闭合错误（Unexpected close marker ']'）时：局部多轮纠偏成功并累加 token")
    void repairsMalformedJsonViaMultiTurnFeedbackAndAccumulatesTokens() {
        String brokenJson = """
                {
                  "thought": "已收集美食信息",
                  "action": "FINISH",
                  "conclusion": "推荐陶陶居",
                  "constraintUse": [
                    {
                      "constraintId": "C1",
                      "status": "APPLIED",
                      "usedAs": "MUST",
                      "reason": "无海鲜"
                    ]
                }
                """;
        String fixedJson = """
                ```json
                {
                  "thought": "已修复闭合括号",
                  "action": "FINISH",
                  "toolDescription": "",
                  "conclusion": "推荐陶陶居",
                  "planDetail": "",
                  "subAgentName": "",
                  "constraintUse": [
                    {
                      "constraintId": "C1",
                      "status": "APPLIED",
                      "usedAs": "MUST",
                      "reason": "无海鲜"
                    }
                  ]
                }
                ```
                """;

        List<Prompt> capturedPrompts = new ArrayList<>();
        when(mockChatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            capturedPrompts.add(inv.getArgument(0));
            if (capturedPrompts.size() == 1) {
                return textResponse(brokenJson, 100, 50);
            }
            return textResponse(fixedJson, 130, 40);
        });

        SubAgentReActContextVO context = new SubAgentReActContextVO();
        context.setOrchestratorPlan("找广州美食");
        PlanDetailVO result = plannerService.doSubAgentPlanReAct(context, "FoodAgent");

        assertThat(result.getAction()).isEqualTo("FINISH");
        assertThat(result.getConclusion()).isEqualTo("推荐陶陶居");
        assertThat(result.getConstraintUse()).hasSize(1);
        assertThat(result.getConstraintUse().get(0).getConstraintId()).isEqualTo("C1");
        assertThat(result.getConstraintUse().get(0).getStatus()).isEqualTo("APPLIED");

        verify(mockChatModel, times(2)).call(any(Prompt.class));

        // 第二轮对话必须携带第一轮错误输出(AssistantMessage)和具体异常信息(UserMessage)
        List<Message> retryMessages = capturedPrompts.get(1).getInstructions();
        assertThat(retryMessages).hasSize(4); // System + User(初始) + Assistant(坏JSON) + User(纠偏提示)
        assertThat(retryMessages.get(2)).isInstanceOf(AssistantMessage.class);
        assertThat(retryMessages.get(2).getText()).isEqualTo(brokenJson);
        assertThat(retryMessages.get(3)).isInstanceOf(UserMessage.class);
        assertThat(retryMessages.get(3).getText())
                .contains("JSON")
                .contains("Unexpected close marker ']'");

        verify(mockLogService).recordPlannerCall(
                eq("FoodAgent"),
                eq("v3"),
                anyString(),
                anyString(),
                anyString(),
                eq(fixedJson),
                eq(result),
                anyLong(),
                eq(true),
                isNull(),
                eq(230),
                eq(90)
        );
    }

    @Test
    @DisplayName("连续 3 次均输出非法 JSON（耗尽纠偏次数）时：抛出异常且保留最后一次真实坏文本到 llm_call_log")
    void exhaustsRepairRetriesAndStillRecordsLastRawBrokenOutput() {
        String brokenAttempt1 = "{ \"action\": \"FINISH\", \"broken\": [ }";
        String brokenAttempt2 = "{ \"action\": \"FINISH\", \"broken\": [ }";
        String brokenAttempt3 = "{ \"action\": \"FINISH\", \"lastBroken\": [ }";

        when(mockChatModel.call(any(Prompt.class)))
                .thenReturn(textResponse(brokenAttempt1, 10, 5))
                .thenReturn(textResponse(brokenAttempt2, 20, 6))
                .thenReturn(textResponse(brokenAttempt3, 30, 7));

        assertThatThrownBy(() -> plannerService.doTravelPlan("去广州", "无"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Unexpected close marker '}'");

        verify(mockChatModel, times(3)).call(any(Prompt.class));

        ArgumentCaptor<String> llmOutputCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> errorMsgCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockLogService).recordPlannerCall(
                eq("Planner"),
                eq("v0"),
                anyString(),
                anyString(),
                eq("无"),
                llmOutputCaptor.capture(),
                isNull(),
                anyLong(),
                eq(false),
                errorMsgCaptor.capture(),
                eq(60),
                eq(18)
        );
        assertThat(llmOutputCaptor.getValue()).isEqualTo(brokenAttempt3);
        assertThat(errorMsgCaptor.getValue()).contains("Unexpected close marker '}'");
    }

    @Test
    @DisplayName("非 JSON 解析类异常（如网络超时）不触发局部纠偏重试，直接失败留痕")
    void doesNotRetryOnNonJsonTransportException() {
        when(mockChatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("Read timed out"));

        assertThatThrownBy(() -> plannerService.doSubAgentPlan("查景点", "无", "RouteAgent"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Read timed out");

        verify(mockChatModel, times(1)).call(any(Prompt.class));
        verify(mockLogService).recordPlannerCall(
                eq("RouteAgent"),
                eq("v3"),
                anyString(),
                anyString(),
                eq("无"),
                eq("null"),
                isNull(),
                anyLong(),
                eq(false),
                eq("Read timed out"),
                eq(0),
                eq(0)
        );
    }
}
