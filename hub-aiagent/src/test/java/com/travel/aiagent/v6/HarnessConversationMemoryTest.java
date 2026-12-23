package com.travel.aiagent.v6;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.core.rag.ToolRagChannel;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.memory.ChatCompactionService;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v6.agent.TravelSubagentCatalog;
import com.travel.aiagent.v6.tool.TravelRagTool;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import com.travel.hubtools.client.TavilyApiClient;
import com.travel.hubtools.tool.search.TavilySearchTool;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 使用真实 HarnessAgent，在模型入口验证最终可见的消息，而非只验证历史查询调用。 */
class HarnessConversationMemoryTest {
    @TempDir Path workspace;
    private final ChatHistoryRepository repository = mock(ChatHistoryRepository.class);
    private final TravelTaskRepository tasks = mock(TravelTaskRepository.class);
    private final ChatCompactionService memory = mock(ChatCompactionService.class);
    private HarnessTravelEngine engine;

    @AfterEach
    void close() {
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    @DisplayName("同一窗口只注入业务历史一次，禁止恢复框架旧消息；切换窗口不串话，完成后检查压缩")
    void loadsOnlySelectedHistoryPerTurn() {
        CapturingModel root = new CapturingModel(answer("首轮未入选回复"), answer("次轮回复"), answer("新窗口回复"));
        start(root, new CapturingModel());
        run("sess_a", 10L, "首轮未入选输入", new ChatCompactionService.History(null, List.of()));
        run("sess_a", 11L, "本轮问题", history());
        run("sess_b", 12L, "另一个窗口的问题", new ChatCompactionService.History(null, List.of()));

        assertThat(root.calls).hasSize(3);
        List<Msg> second = root.calls.get(1);
        assertThat(second).filteredOn(m -> m.getRole() == MsgRole.SYSTEM)
                .noneMatch(m -> String.valueOf(m.getTextContent()).contains("早期摘要"));
        assertThat(texts(second)).doesNotContain("首轮未入选输入", "首轮未入选回复")
                .containsOnlyOnce("早期摘要").containsOnlyOnce("历史提问").containsOnlyOnce("历史答复")
                .containsOnlyOnce("本轮问题").containsSubsequence("早期摘要", "历史提问", "历史答复", "本轮问题");
        assertThat(second.stream().filter(m -> String.valueOf(m.getTextContent()).matches("(?s).*(历史提问|历史答复|本轮问题).*"))
                .map(Msg::getRole).toList()).containsExactly(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.USER);
        assertThat(texts(root.calls.get(2))).containsOnlyOnce("另一个窗口的问题")
                .doesNotContain("早期摘要", "历史提问", "历史答复", "本轮问题", "次轮回复", "首轮未入选");
        verify(memory, timeout(3000).times(2)).compactHistory("u", "sess_a");
        verify(memory, timeout(3000)).compactHistory("u", "sess_b");
    }

    @Test
    @DisplayName("真实派发子专家时只传任务，不注入主控历史、摘要及原始用户请求")
    void delegatesTaskWithoutParentHistory() {
        ChatResponse spawn = ChatResponse.builder().content(List.of(new ToolUseBlock("dispatch-1", "agent_spawn",
                Map.of("agent_id", TravelTaskTools.GROUP_NAME, "task", "只查京都待办清单", "timeout_seconds", 0))))
                .finishReason("tool_calls").build();
        ChatResponse retry = ChatResponse.builder().content(List.of(new ToolUseBlock("dispatch-2", "agent_spawn",
                Map.of("agent_id", TravelTaskTools.GROUP_NAME, "task", "查询京都本周待办", "timeout_seconds", 0))))
                .finishReason("tool_calls").build();
        CapturingModel root = new CapturingModel(spawn, retry, answer("汇总完毕"));
        CapturingModel child = new CapturingModel(answer("CLARIFY：需要查询的时间范围"), answer("京都待办为空"));
        start(root, child);
        run("sess_a", 20L, "请处理我的原始请求", history());

        assertThat(root.calls).hasSize(3);
        assertThat(root.toolNames).contains("agent_spawn")
                .doesNotContain("agent_send", "agent_list", "memory_search", "session_search");
        assertThat(texts(root.calls.get(0))).contains("早期摘要", "历史提问", "历史答复", "请处理我的原始请求");
        assertThat(child.calls).hasSize(2);
        assertThat(texts(child.calls.get(1))).containsOnlyOnce("查询京都本周待办")
                .doesNotContain("只查京都待办清单", "需要查询的时间范围", "早期摘要", "历史答复");
        assertThat(texts(child.calls.get(0))).containsOnlyOnce("只查京都待办清单")
                .doesNotContain("早期摘要", "历史提问", "历史答复", "请处理我的原始请求");
        verify(memory, timeout(3000)).compactHistory("u", "sess_a");
    }

    @Test
    @DisplayName("主控漏传日期时仍拦截专家越界写入，工具反馈进入下一轮，只有修正稿落库并获得回执")
    void correctsDateBeforeWrite() {
        ChatResponse spawn = ChatResponse.builder().content(List.of(new ToolUseBlock("spawn", "agent_spawn",
                Map.of("agent_id", TravelTaskTools.GROUP_NAME, "task", "保存大阪行程", "timeout_seconds", 0))))
                .finishReason("tool_calls").build();
        CapturingModel root = new CapturingModel(spawn, answer("已保存 [F1]"));
        CapturingModel child = new CapturingModel(writeDate("4月6日"), writeDate("4月5日"), answer("已保存 [F1]"));
        start(root, child);
        var valid = List.of(new TravelTaskRepository.TaskDraft("大阪", "4月5日", List.of()));
        when(tasks.replacePending("u", "sess_a", 21L, "tr-21", valid)).thenReturn(1);
        run("sess_a", 21L, "只安排4月1日至4月5日的旅行，请保存大阪行程", history());
        assertThat(toolOutputs(child.calls.get(1))).contains("DATE_OUT_OF_RANGE", "4月6日", "4月1日至4月5日")
                .doesNotContain("[F1]");
        assertThat(toolOutputs(child.calls.get(2))).contains("[F1]", "共 1 条");
        verify(tasks).replacePending("u", "sess_a", 21L, "tr-21", valid);
        verifyNoMoreInteractions(tasks);
    }

    private static ChatResponse writeDate(String date) {
        return ChatResponse.builder().content(List.of(new ToolUseBlock("write-" + date, "replacePendingTasks",
                Map.of("tasksJson", "[{\"destination\":\"大阪\",\"plannedDate\":\"" + date + "\"}]"))))
                .finishReason("tool_calls").build();
    }

    private static String toolOutputs(List<Msg> messages) {
        return String.join("\n", messages.stream().flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                .flatMap(b -> b.getOutput().stream()).filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText()).toList());
    }

    @Test
    @DisplayName("压缩前用户预算仍然生效，主控可核算，专家绕过预检也不能写入超额稿")
    void checksBudgetAtBothBoundaries() {
        String json = """
                [{"destination":"广州","costsComplete":true,"costs":[
                {"id":"hotel","amount":2000,"currency":"CNY"},{"id":"route","amount":2200,"currency":"CNY"},
                {"id":"food","amount":1200,"currency":"CNY"},{"id":"ticket","amount":500,"currency":"CNY"}]}]
                """;
        when(repository.constraintInputs("u", "sess_a", 50L)).thenReturn(List.of("总预算5000元", "妈妈不能久站"));
        CapturingModel reviewer = new CapturingModel(answer("""
                [{"turn":1,"op":"SET","key":"mother.standing","quote":"妈妈不能久站","impact":"SAFETY"}]
                """));
        CapturingModel root = new CapturingModel(call("checkPlanBudget", Map.of("tasksJson", json)),
                call("agent_spawn", Map.of("agent_id", TravelTaskTools.GROUP_NAME, "task", "保存广州清单", "timeout_seconds", 0)),
                answer("超额，尚未保存"));
        CapturingModel child = new CapturingModel(call("replacePendingTasks", Map.of("tasksJson", json)), answer("超额"));
        start(root, child, reviewer);
        run("sess_a", 50L, "按之前的要求保存", new ChatCompactionService.History("助手估计8000元 [F1]", List.of()));
        assertThat(texts(root.calls.getFirst())).contains("妈妈不能久站", "总预算5000元").doesNotContain("[F1]");
        assertThat(toolOutputs(root.calls.get(1))).contains("BUDGET_EXCEEDED", "5900", "5000");
        assertThat(toolOutputs(child.calls.get(1))).contains("BUDGET_EXCEEDED");
        assertThat(reviewer.calls).hasSize(1);
        assertThat(texts(reviewer.calls.getFirst())).doesNotContain("助手估计");
        verifyNoMoreInteractions(tasks);
    }

    @Test
    void reviewsFinalReferencesWithRealToolOutput() {
        CapturingModel root = new CapturingModel(call("agent_spawn", Map.of("agent_id", TravelTaskTools.GROUP_NAME,
                "task", "保存大阪行程", "timeout_seconds", 0)), answer("已保存两条 [F1]"));
        CapturingModel child = new CapturingModel(writeDate("4月5日"), answer("已保存 [F1]"));
        CapturingModel reviewer = new CapturingModel(answer("[]"),
                answer("[{\"index\":0,\"verdict\":\"CONTRADICTED\",\"quote\":\"共 1 条\"}]"));
        when(tasks.replacePending("u", "sess_a", 51L, "tr-51", List.of(new TravelTaskRepository.TaskDraft("大阪", "4月5日", List.of())))).thenReturn(1);
        start(root, child, reviewer);
        run("sess_a", 51L, "保存大阪行程", history());
        assertThat(reviewer.calls).hasSize(2);
        assertThat(texts(reviewer.calls.get(1))).contains("共 1 条", "已保存两条").doesNotContain("历史提问");
    }

    @Test
    @DisplayName("同一专家两次派发各自裁剪，真实模型看到的工具随任务变化，工具往返不重复检索")
    void selectsSchemasPerDelegation() {
        var channel = mock(ToolRagChannel.class);
        var queries = new CopyOnWriteArrayList<String>();
        when(channel.retrieveCandidates(any(), any())).thenAnswer(invocation -> {
            queries.add(invocation.<org.springframework.ai.rag.Query>getArgument(0).text());
            return List.of(new Document("[TOOL_BEAN_NAME: deleteTravelTask]"),
                    new Document("[TOOL_BEAN_NAME: webSearchTool]"),
                    new Document("[TOOL_BEAN_NAME: " + (queries.size() == 1 ? "newsSearchTool" : "travelGuideSearchTool") + "]"));
        });
        var root = new CapturingModel(
                call("spawn-hotel-news", "agent_spawn", Map.of("agent_id", "HotelAgent", "task", "查询酒店新闻", "timeout_seconds", 0)),
                call("spawn-hotel-guide", "agent_spawn", Map.of("agent_id", "HotelAgent", "task", "查找住宿攻略", "timeout_seconds", 0)),
                call("spawn-task-query", "agent_spawn", Map.of("agent_id", TravelTaskTools.GROUP_NAME, "task", "查询行程", "timeout_seconds", 0)),
                answer("汇总"));
        var child = new CapturingModel(call("newsSearchTool", Map.of("query", "酒店新闻")), answer("新闻"),
                answer("攻略"), answer("行程"));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("tool-rag.v6.top-k", 1)));
            context.registerBean(ToolRagChannel.class, () -> channel);
            context.registerBean(TavilyApiClient.class, () -> mock(TavilyApiClient.class));
            context.registerBean(TavilySearchTool.class, () -> mock(TavilySearchTool.class));
            context.registerBean(TravelRagTool.class, () -> mock(TravelRagTool.class));
            context.registerBean(TravelTaskToolAdapter.class, () -> new TravelTaskToolAdapter(mock(TravelTaskReadExecutor.class), tasks, new ObjectMapper()));
            context.register(TravelSubagentCatalog.class);
            context.refresh();
            start(root, child, null, context.getBean(TravelTaskToolAdapter.class), context.getBean(TravelSubagentCatalog.class));
            run("sess_a", 60L, "原始提问", history());
        }
        assertThat(queries).containsExactly("查询酒店新闻", "查找住宿攻略");
        assertThat(child.schemas).hasSize(4);
        assertThat(child.schemas.get(0)).containsExactlyInAnyOrder("newsSearchTool", "webSearchTool", "searchTravelKnowledge");
        assertThat(child.schemas.get(1)).isEqualTo(child.schemas.get(0));
        assertThat(child.schemas.get(2)).containsExactlyInAnyOrder("travelGuideSearchTool", "webSearchTool", "searchTravelKnowledge");
        assertThat(child.schemas.get(3)).containsExactlyInAnyOrder("queryTravelTasks", "deleteTravelTask", "replacePendingTasks", "updateTravelTaskStatus");
        assertThat(root.toolNames).contains("agent_spawn", "checkPlanBudget");
    }

    private static ChatResponse call(String name, Map<String, Object> input) {
        return call("call-" + name, name, input);
    }

    private static ChatResponse call(String id, String name, Map<String, Object> input) {
        return ChatResponse.builder().content(List.of(new ToolUseBlock(id, name, input)))
                .finishReason("tool_calls").build();
    }

    private void start(Model root, Model child) {
        start(root, child, null);
    }

    private void start(Model root, Model child, Model reviewer) {
        ObjectMapper mapper = new ObjectMapper();
        TravelTaskToolAdapter adapter = new TravelTaskToolAdapter(mock(TravelTaskReadExecutor.class),
                tasks, mapper);
        start(root, child, reviewer, adapter, new TravelSubagentCatalog(adapter, null, mapper));
    }

    private void start(Model root, Model child, Model reviewer, TravelTaskToolAdapter adapter, TravelSubagentCatalog catalog) {
        when(repository.closeRound(anyLong(), anyString(), eq(ChatHistoryDO.FinishReason.FINISH), anyInt(), anyInt()))
                .thenReturn(true);
        engine = new HarnessTravelEngine(root, child, adapter, catalog,
                Tracer.NOOP, new AgentMetrics(new SimpleMeterRegistry()), new AgentSessionRegistry(), repository,
                null, memory, workspace, 8, reviewer);
    }

    private void run(String session, long id, String prompt, ChatCompactionService.History history) {
        String trace = "tr-" + id;
        when(repository.openRound("u", session, trace, prompt)).thenReturn(id);
        when(memory.loadHistory("u", session, id)).thenReturn(history);
        engine.executeStream(prompt, "u", session, trace).blockLast(Duration.ofSeconds(10));
        verify(memory).loadHistory("u", session, id);
    }

    private static ChatCompactionService.History history() {
        ChatHistoryDO previous = ChatHistoryDO.builder().id(8L).userId("u").sessionId("sess_a")
                .userInput("历史提问").finalReply("历史答复").finishReason(ChatHistoryDO.FinishReason.FINISH).build();
        return new ChatCompactionService.History("早期摘要", List.of(previous));
    }

    private static String texts(List<Msg> messages) {
        return String.join("\n", messages.stream().map(Msg::getTextContent).toList());
    }

    private static ChatResponse answer(String text) {
        return ChatResponse.builder().content(List.of(TextBlock.builder().text(text).build())).finishReason("stop").build();
    }

    private static final class CapturingModel implements Model {
        private final List<List<Msg>> calls = new CopyOnWriteArrayList<>();
        private final List<String> toolNames = new CopyOnWriteArrayList<>();
        private final List<List<String>> schemas = new CopyOnWriteArrayList<>();
        private final ChatResponse[] responses;

        CapturingModel(ChatResponse... responses) {
            this.responses = responses;
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            calls.add(List.copyOf(messages));
            if (tools != null) {
                schemas.add(tools.stream().map(ToolSchema::getName).toList());
                tools.forEach(tool -> toolNames.add(tool.getName()));
            }
            return Flux.just(responses[calls.size() - 1]);
        }

        @Override
        public String getModelName() {
            return "memory-test";
        }
    }
}
