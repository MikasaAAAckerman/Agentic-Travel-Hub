package com.travel.aiagent.v3;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.travel.aiagent.common.constant.GraphStateKey;
import com.travel.aiagent.common.constant.PlanActionEnum;
import com.travel.aiagent.common.memory.ChatCompactionService;
import com.travel.aiagent.common.memory.RoundMemory;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.repository.LlmCallLogRepository;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v3.graph.OrchestratorGraph;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("单测：OrchestratorGraphAgent 行程清单 SSE 控制信号")
class OrchestratorGraphAgentStreamSignalTest {

    private CompiledGraph mockCompiledGraph;
    private OrchestratorGraphAgent orchestratorGraphAgent;

    @BeforeEach
    void setUp() {
        mockCompiledGraph = mock(CompiledGraph.class);
        OrchestratorGraph mockGraph = mock(OrchestratorGraph.class);
        when(mockGraph.buildGraph()).thenReturn(mockCompiledGraph);

        orchestratorGraphAgent = new OrchestratorGraphAgent(mockGraph);
        RoundMemory roundMemory = mock(RoundMemory.class);
        AgentSessionRegistry registry = mock(AgentSessionRegistry.class);
        AgentMetrics metrics = mock(AgentMetrics.class);
        ChatHistoryRepository chatRepo = mock(ChatHistoryRepository.class);
        LlmCallLogRepository logRepo = mock(LlmCallLogRepository.class);
        ChatCompactionService compaction = mock(ChatCompactionService.class);

        when(chatRepo.openRound(any(), any(), any(), any())).thenReturn(101L);
        when(logRepo.sumTokensByChatId(101L)).thenReturn(new LlmCallLogRepository.TokenTotals(10, 5));

        ReflectionTestUtils.setField(orchestratorGraphAgent, "roundMemory", roundMemory);
        ReflectionTestUtils.setField(orchestratorGraphAgent, "agentSessionRegistry", registry);
        ReflectionTestUtils.setField(orchestratorGraphAgent, "agentMetrics", metrics);
        ReflectionTestUtils.setField(orchestratorGraphAgent, "chatHistoryRepository", chatRepo);
        ReflectionTestUtils.setField(orchestratorGraphAgent, "llmCallLogRepository", logRepo);
        ReflectionTestUtils.setField(orchestratorGraphAgent, "chatCompactionService", compaction);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    private static NodeOutput nodeOutput(String node, Map<String, Object> stateData) {
        return NodeOutput.of(node, node, new OverAllState(stateData), null);
    }

    @Test
    @DisplayName("调用了 UserTravelTaskAgent 并正常 FINISH 时：正文末尾发射 __EVENT__:TASKS_UPDATED 控制帧")
    void emitsTasksUpdatedSignalWhenTaskAgentRanAndFinished() {
        when(mockCompiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.just(
                nodeOutput(TravelTaskTools.GROUP_NAME, Map.of(
                        GraphStateKey.SUB_AGENT_NAME.getKey(), TravelTaskTools.GROUP_NAME
                )),
                nodeOutput("planner", Map.of(
                        GraphStateKey.ACTION.getKey(), PlanActionEnum.FINISH.getType(),
                        GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), "已写入 11 条行程清单"
                )),
                nodeOutput("finish", Map.of(
                        GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), "已写入 11 条行程清单"
                ))
        ));

        List<String> frames = orchestratorGraphAgent
                .executeStream("规划并记下", "yonghu", "session_001", "tr-1")
                .collectList()
                .block();

        assertThat(frames).isNotNull();
        assertThat(frames.get(frames.size() - 2)).contains("最终规划完成").contains("已写入 11 条行程清单");
        assertThat(frames.get(frames.size() - 1)).isEqualTo(OrchestratorGraphAgent.SSE_TASKS_UPDATED_SIGNAL);
    }

    @Test
    @DisplayName("未调用 UserTravelTaskAgent 时：不发射 __EVENT__:TASKS_UPDATED 信号")
    void doesNotEmitSignalWithoutTaskAgent() {
        when(mockCompiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.just(
                nodeOutput("FoodAgent", Map.of(
                        GraphStateKey.SUB_AGENT_NAME.getKey(), "FoodAgent"
                )),
                nodeOutput("finish", Map.of(
                        GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), "纯规划回答"
                ))
        ));

        List<String> frames = orchestratorGraphAgent
                .executeStream("只帮我规划", "yonghu", "session_001", "tr-2")
                .collectList()
                .block();

        assertThat(frames).isNotNull();
        assertThat(frames).noneMatch(OrchestratorGraphAgent.SSE_TASKS_UPDATED_SIGNAL::equals);
    }

    @Test
    @DisplayName("走 clarify 澄清路径时：不发射自动弹窗控制信号")
    void doesNotEmitSignalOnClarify() {
        when(mockCompiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.just(
                nodeOutput(TravelTaskTools.GROUP_NAME, Map.of(
                        GraphStateKey.SUB_AGENT_NAME.getKey(), TravelTaskTools.GROUP_NAME
                )),
                nodeOutput("clarify", Map.of(
                        GraphStateKey.ACTION.getKey(), PlanActionEnum.CLARIFY.getType(),
                        GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), "请确认想改哪一条"
                ))
        ));

        List<String> frames = orchestratorGraphAgent
                .executeStream("改一下广州那个", "yonghu", "session_001", "tr-3")
                .collectList()
                .block();

        assertThat(frames).isNotNull();
        assertThat(frames).noneMatch(OrchestratorGraphAgent.SSE_TASKS_UPDATED_SIGNAL::equals);
    }
}
