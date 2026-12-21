package com.travel.aiagent.v6;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v6.agent.TravelSubagentCatalog;
import com.travel.aiagent.v6.hook.V6ProgressEvent;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.HarnessAgent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.reactivestreams.Subscription;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("单测：HarnessTravelEngine 子专家编排、持久化记忆与行程信号")
class HarnessTravelEngineTest {

    @TempDir
    Path tempWorkspace;

    private TravelTaskReadExecutor readExecutor;
    private TravelTaskRepository taskRepository;
    private ChatHistoryRepository chatHistoryRepository;
    private TravelTaskToolAdapter toolAdapter;
    private TravelSubagentCatalog subagentCatalog;
    private AgentMetrics agentMetrics;
    private final List<HarnessTravelEngine> createdEngines = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (HarnessTravelEngine engine : createdEngines) {
            engine.close();
        }
        createdEngines.clear();
    }

    @BeforeEach
    void setUp() {
        readExecutor = mock(TravelTaskReadExecutor.class);
        taskRepository = mock(TravelTaskRepository.class);
        chatHistoryRepository = mock(ChatHistoryRepository.class);
        ObjectMapper mapper = new ObjectMapper();
        toolAdapter = new TravelTaskToolAdapter(readExecutor, taskRepository, mapper);
        subagentCatalog = new TravelSubagentCatalog(toolAdapter, null, mapper);
        agentMetrics = new AgentMetrics(new SimpleMeterRegistry());
        when(chatHistoryRepository.openRound(eq("user_1"), eq("sess_1"), eq("tr-1"), eq("规划京都行程")))
                .thenReturn(100L);
    }

    @Test
    @DisplayName("主控只允许新派发，不开放本地记忆工具，保留六位专家")
    void disablesLocalMemoryAndRegistersSixSubagents() {
        Model stubModel = staticModel("你好！");
        HarnessTravelEngine engine = newEngine(stubModel, stubModel);

        HarnessAgent agent = engine.getOrCreateAgent();
        Set<String> parentToolNames = agent.getDelegate().getToolkit().getToolNames();

        assertThat(parentToolNames).contains("agent_spawn");
        assertThat(parentToolNames).doesNotContain(
                "agent_send",
                "memory_search",
                "memory_get",
                "memory_save",
                "session_search");
        assertThat(parentToolNames).doesNotContain(
                "read_file",
                "write_file",
                "shell_execute",
                "web_search",
                "web_fetch",
                "replacePendingTasks");

        assertThat(subagentCatalog.specs())
                .extracting(TravelSubagentCatalog.SubagentSpec::name)
                .containsExactly(
                        "WeatherAgent",
                        "FoodAgent",
                        "HotelAgent",
                        "RouteAgent",
                        "EntertainmentAgent",
                        TravelTaskTools.GROUP_NAME);

        TravelSubagentCatalog.SubagentSpec taskSpec = subagentCatalog.specs().stream()
                .filter(s -> TravelTaskTools.GROUP_NAME.equals(s.name()))
                .findFirst()
                .orElseThrow();
        assertThat(taskSpec.toolkitSupplier().get().getToolNames())
                .containsExactlyInAnyOrder(
                        "queryTravelTasks",
                        "replacePendingTasks",
                        "updateTravelTaskStatus",
                        "deleteTravelTask");
    }

    @Test
    @DisplayName("纯问答注入 current_chat_id 上下文，流式输出进度与正文且不发射 TASKS_UPDATED")
    void streamsAnswerWithChatIdContextAndNoTaskSignalForPlainChat() {
        List<List<String>> chatCalls = new ArrayList<>();
        Model capturingModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                List<String> texts = messages.stream().map(Msg::getTextContent).toList();
                if (!isMemoryPrompt(texts)) {
                    chatCalls.add(texts);
                }
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("推荐春季去京都岚山与清水寺。").build()))
                        .usage(new ChatUsage(10, 5, 0.05))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-model";
            }
        };

        HarnessTravelEngine engine = newEngine(capturingModel, capturingModel);
        List<String> frames = engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .collectList()
                .block();

        assertThat(frames).isNotNull();
        assertThat(frames).noneMatch(f -> f.startsWith(V6ProgressEvent.PREFIX));
        assertThat(String.join("", frames)).contains("🎉 最终规划完成").contains("推荐春季去京都岚山与清水寺。");
        assertThat(frames).noneMatch(HarnessTravelEngine.SSE_TASKS_UPDATED_SIGNAL::equals);
        assertThat(chatCalls).hasSize(1);
        assertThat(chatCalls.get(0)).anyMatch(t -> t != null
                && t.contains("today=" + java.time.LocalDate.now())
                && t.contains("current_chat_id=100"));
        verify(chatHistoryRepository).closeRound(
                eq(100L),
                eq("推荐春季去京都岚山与清水寺。"),
                eq(ChatHistoryDO.FinishReason.FINISH),
                eq(10),
                eq(5));
    }

    @Test
    @DisplayName("主控通过 agent_spawn 委派 UserTravelTaskAgent 落库并透传真实 sessionId/chatId 并发射 TASKS_UPDATED")
    void delegatesToSubagentWithParentScopeAndEmitsTasksUpdatedSignal() {
        when(taskRepository.replacePending(eq("user_1"), eq("sess_1"), eq(100L), eq("tr-1"), anyList()))
                .thenReturn(1);

        AtomicInteger parentTurn = new AtomicInteger(0);
        Model parentModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                List<String> texts = messages.stream().map(Msg::getTextContent).toList();
                if (isMemoryPrompt(texts)) {
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("NO_REPLY").build()))
                            .finishReason("stop")
                            .build());
                }
                int currentTurn = parentTurn.getAndIncrement();
                if (currentTurn == 0) {
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(
                                    TextBlock.builder().text("好的，正在安排写入清单...").build(),
                                    new ToolUseBlock(
                                            "spawn-1",
                                            "agent_spawn",
                                            Map.of(
                                                    "agent_id", TravelTaskTools.GROUP_NAME,
                                                    "timeout_seconds", 0,
                                                    "task", "请把京都 Day 1 写入待办清单"))))
                            .usage(new ChatUsage(20, 10, 0.1))
                            .finishReason("tool_calls")
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("已为你保存京都行程。").build()))
                        .usage(new ChatUsage(30, 8, 0.1))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "parent-stub";
            }
        };

        AtomicInteger childTurn = new AtomicInteger(0);
        Model subagentModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                List<String> texts = messages.stream().map(Msg::getTextContent).toList();
                if (isMemoryPrompt(texts)) {
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("NO_REPLY").build()))
                            .finishReason("stop")
                            .build());
                }
                if (childTurn.getAndIncrement() == 0) {
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(new ToolUseBlock(
                                    "tc-1",
                                    "replacePendingTasks",
                                    Map.of("tasksJson", "[{\"destination\":\"京都\",\"plannedDate\":\"Day 1\",\"details\":[]}]"))))
                            .usage(new ChatUsage(15, 7, 0.05))
                            .finishReason("tool_calls")
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("SUBAGENT_INTERNAL_TEXT").build()))
                        .usage(new ChatUsage(12, 6, 0.05))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "subagent-stub";
            }
        };

        HarnessTravelEngine engine = newEngine(parentModel, subagentModel);
        List<String> frames = engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .collectList()
                .block();

        assertThat(frames).isNotNull();
        List<V6ProgressEvent> v6Events = frames.stream()
                .map(f -> V6ProgressEvent.parse(f.trim()))
                .filter(java.util.Objects::nonNull)
                .toList();

        assertThat(v6Events).anyMatch(e -> "clear_preamble".equals(e.type()));
        assertThat(v6Events).anyMatch(e -> "dispatch".equals(e.type())
                && e.agents() != null && e.agents().contains(TravelTaskTools.GROUP_NAME));
        assertThat(v6Events).anyMatch(e -> "subagent_start".equals(e.type())
                && TravelTaskTools.GROUP_NAME.equals(e.agent())
                && e.task() != null && e.task().contains("京都 Day 1"));
        assertThat(v6Events).anyMatch(e -> "tool_start".equals(e.type())
                && "replacePendingTasks".equals(e.tool())
                && "写入待定行程草案".equals(e.label())
                && e.detail() != null && e.detail().contains("京都"));
        assertThat(v6Events).anyMatch(e -> "tool_done".equals(e.type())
                && "replacePendingTasks".equals(e.tool())
                && Boolean.TRUE.equals(e.success()));
        assertThat(v6Events).anyMatch(e -> "subagent_done".equals(e.type())
                && TravelTaskTools.GROUP_NAME.equals(e.agent())
                && Boolean.TRUE.equals(e.success()));
        // 原始的 agent_spawn 控制类调用不应污染前端执行树展示
        assertThat(v6Events).noneMatch(e -> "tool_start".equals(e.type()) && "agent_spawn".equals(e.tool()));
        assertThat(frames.get(frames.size() - 2)).isEqualTo(HarnessTravelEngine.FINAL_BANNER);
        assertThat(frames.get(frames.size() - 1)).isEqualTo(HarnessTravelEngine.SSE_TASKS_UPDATED_SIGNAL);

        int subDoneIdx = -1;
        int bannerIdx = -1;
        for (int i = 0; i < frames.size(); i++) {
            V6ProgressEvent evt = V6ProgressEvent.parse(frames.get(i).trim());
            if (evt != null && "subagent_done".equals(evt.type())) {
                subDoneIdx = i;
            }
            if (HarnessTravelEngine.FINAL_BANNER.equals(frames.get(i))) {
                bannerIdx = i;
            }
        }
        assertThat(subDoneIdx).isGreaterThanOrEqualTo(0);
        assertThat(bannerIdx).isGreaterThan(subDoneIdx);

        String merged = String.join("", frames);
        assertThat(merged).contains("已为你保存京都行程。");
        assertThat(merged).doesNotContain("SUBAGENT_INTERNAL_TEXT");
        verify(taskRepository).replacePending(eq("user_1"), eq("sess_1"), eq(100L), eq("tr-1"), anyList());
        // 工具调用前的过渡闲聊已被清空，因此落库的最终回复应仅保留正式结论
        verify(chatHistoryRepository).closeRound(
                eq(100L),
                eq("已为你保存京都行程。"),
                eq(ChatHistoryDO.FinishReason.FINISH),
                eq(77),
                eq(31));
    }

    @Test
    @DisplayName("业务历史不可用时，即便复用工作区也不从本地恢复历史或提取记忆")
    void ignoresLocalMemoryAcrossEngineRecreations() {
        List<List<String>> chatCalls = new ArrayList<>();
        AtomicInteger memoryFlushCalls = new AtomicInteger(0);
        Model recordingModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                List<String> texts = messages.stream().map(Msg::getTextContent).toList();
                if (isMemoryPrompt(texts)) {
                    memoryFlushCalls.incrementAndGet();
                } else {
                    chatCalls.add(texts);
                }
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("收到").build()))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-model";
            }
        };

        HarnessTravelEngine firstEngine = newEngine(recordingModel, recordingModel);
        firstEngine.executeStream("第一轮想去奈良", "user_1", "sess_A", "tr-a1").collectList().block();
        firstEngine.executeStream("新窗口问大阪", "user_1", "sess_B", "tr-b1").collectList().block();

        // 模拟服务重启：使用指向同一 workspaceRoot 的全新 HarnessTravelEngine 实例
        HarnessTravelEngine restartedEngine = newEngine(recordingModel, recordingModel);
        restartedEngine.executeStream("重启后继续聊奈良预算", "user_1", "sess_A", "tr-a2").collectList().block();
        restartedEngine.executeStream("另一个用户同窗口名", "user_2", "sess_A", "tr-u2").collectList().block();

        assertThat(chatCalls).hasSize(4);
        assertThat(chatCalls.get(1)).noneMatch(t -> t != null && t.contains("第一轮想去奈良"));
        assertThat(chatCalls.get(2)).noneMatch(t -> t != null && t.contains("第一轮想去奈良"));
        assertThat(chatCalls.get(3)).noneMatch(t -> t != null && t.contains("第一轮想去奈良"));
        assertThat(memoryFlushCalls.get()).isZero();
    }

    @Test
    @DisplayName("内层订阅尚未绑定时停止，迟到的订阅被取消且只写一次取消终态")
    void cancelsBeforeInnerSubscriptionBinds() {
        AtomicReference<Subscription> outer = new AtomicReference<>();
        AtomicInteger innerCancels = new AtomicInteger();
        HarnessTravelEngine engine = engineWithEvents(Flux.defer(() -> {
            outer.get().cancel();
            return Flux.<AgentEvent>never().doOnCancel(innerCancels::incrementAndGet);
        }));
        List<String> frames = new ArrayList<>();
        engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .doOnSubscribe(outer::set).subscribe(frames::add);
        assertThat(innerCancels.get()).isEqualTo(1);
        assertThat(frames).isEmpty();
        verifySingleClose("（用户已停止本次规划）", ChatHistoryDO.FinishReason.CANCELLED);
    }

    @Test
    @DisplayName("首段正文触发下游取消，内层立即收到取消且不再输出结束标记")
    void cancelsWhileReceivingFirstDelta() {
        TextBlockDeltaEvent delta = mock(TextBlockDeltaEvent.class);
        when(delta.getDelta()).thenReturn("第一段");
        AtomicInteger innerCancels = new AtomicInteger();
        HarnessTravelEngine engine = engineWithEvents(Flux.<AgentEvent>just(delta, delta)
                .doOnCancel(innerCancels::incrementAndGet));
        List<String> frames = engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .take(1).collectList().block(Duration.ofSeconds(3));
        assertThat(frames).containsExactly("第一段");
        assertThat(innerCancels.get()).isEqualTo(1);
        verifySingleClose("（用户已停止本次规划）", ChatHistoryDO.FinishReason.CANCELLED);
    }

    @Test
    @DisplayName("正常完成已获终态，发送兜底正文时的重入取消不覆盖完成记录")
    void completionWinsOverReentrantCancellation() {
        HarnessTravelEngine engine = engineWithEvents(Flux.empty());
        engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .take(1).blockLast(Duration.ofSeconds(3));
        verifySingleClose("", ChatHistoryDO.FinishReason.FINISH);
    }

    @Test
    @DisplayName("订阅阶段同步失败时只写一次失败终态并传递异常")
    void failureClosesRoundOnce() {
        HarnessTravelEngine engine = engineWithEvents(Flux.defer(() -> {
            throw new IllegalStateException("启动失败");
        }));
        assertThatThrownBy(() -> engine.executeStream("规划京都行程", "user_1", "sess_1", "tr-1")
                .blockLast(Duration.ofSeconds(3))).isInstanceOf(IllegalStateException.class).hasMessage("启动失败");
        verifySingleClose(null, ChatHistoryDO.FinishReason.FAILED);
    }

    private void verifySingleClose(String reply, String reason) {
        verify(chatHistoryRepository).openRound("user_1", "sess_1", "tr-1", "规划京都行程");
        verify(chatHistoryRepository).constraintInputs("user_1", "sess_1", 100L);
        verify(chatHistoryRepository).closeRound(100L, reply, reason, 0, 0);
        verifyNoMoreInteractions(chatHistoryRepository);
    }

    private HarnessTravelEngine engineWithEvents(Flux<AgentEvent> events) {
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.streamEvents(org.mockito.ArgumentMatchers.<Msg>anyList(), any(RuntimeContext.class))).thenReturn(events);
        return new HarnessTravelEngine(staticModel("未调用"), null, toolAdapter, subagentCatalog,
                Tracer.NOOP, agentMetrics, new AgentSessionRegistry(), chatHistoryRepository, tempWorkspace, 8) {
            @Override
            HarnessAgent getOrCreateAgent() {
                return agent;
            }
        };
    }

    private static boolean isMemoryPrompt(List<String> texts) {
        return texts.stream().anyMatch(t -> t != null
                && (t.contains("You are a memory extraction assistant")
                || t.contains("You are a memory consolidation assistant")));
    }

    private HarnessTravelEngine newEngine(Model streamingModel, Model compactionModel) {
        HarnessTravelEngine engine = new HarnessTravelEngine(
                streamingModel,
                compactionModel,
                toolAdapter,
                subagentCatalog,
                Tracer.NOOP,
                agentMetrics,
                new AgentSessionRegistry(),
                chatHistoryRepository,
                tempWorkspace,
                8
        );
        createdEngines.add(engine);
        return engine;
    }

    private static Model staticModel(String replyText) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                List<ContentBlock> blocks = List.of(TextBlock.builder().text(replyText).build());
                return Flux.just(ChatResponse.builder()
                        .content(blocks)
                        .usage(new ChatUsage(10, 5, 0.05))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-model";
            }
        };
    }
}
