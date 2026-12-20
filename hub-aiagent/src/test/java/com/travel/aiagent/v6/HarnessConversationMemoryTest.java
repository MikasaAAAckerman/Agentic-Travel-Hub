package com.travel.aiagent.v6;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.memory.ChatCompactionService;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v6.agent.TravelSubagentCatalog;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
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
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 使用真实 HarnessAgent，在模型入口验证最终可见的消息，而非只验证历史查询调用。 */
class HarnessConversationMemoryTest {
    @TempDir Path workspace;
    private final ChatHistoryRepository repository = mock(ChatHistoryRepository.class);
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

    private void start(Model root, Model child) {
        when(repository.closeRound(anyLong(), anyString(), eq(ChatHistoryDO.FinishReason.FINISH), anyInt(), anyInt()))
                .thenReturn(true);
        ObjectMapper mapper = new ObjectMapper();
        TravelTaskToolAdapter adapter = new TravelTaskToolAdapter(mock(TravelTaskReadExecutor.class),
                mock(TravelTaskRepository.class), mapper);
        engine = new HarnessTravelEngine(root, child, adapter, new TravelSubagentCatalog(adapter, null, mapper),
                Tracer.NOOP, new AgentMetrics(new SimpleMeterRegistry()), new AgentSessionRegistry(), repository,
                null, memory, workspace, 8);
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
        private final ChatResponse[] responses;

        CapturingModel(ChatResponse... responses) {
            this.responses = responses;
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            calls.add(List.copyOf(messages));
            if (tools != null) {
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
