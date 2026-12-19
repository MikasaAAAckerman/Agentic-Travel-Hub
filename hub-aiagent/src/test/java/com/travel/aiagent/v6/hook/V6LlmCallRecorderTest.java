package com.travel.aiagent.v6.hook;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.common.metrics.LlmCallMetrics;
import com.travel.aiagent.common.repository.LlmCallLogRepository;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.common.domain.LlmCallLog;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 校验 v6 观测副本的字段边界，以及与历史版本共享服务时的用量隔离。 */
class V6LlmCallRecorderTest {
    private final LlmCallLogRepository repository = mock(LlmCallLogRepository.class);
    private final LlmCallMetrics metrics = mock(LlmCallMetrics.class);
    private final LlmCallLogService service = new LlmCallLogService(repository, metrics);
    private final V6LlmCallRecorder recorder = new V6LlmCallRecorder(service);

    @Test
    void legacyEstimatesButV6OnlyReportsProviderUsage() {
        service.recordCall("PLANNER", "legacy", "model", "v3", null, "天气", null,
                "晴天", null, null, null, 5L, true, null, 0, 0);
        var snapshot = capture(List.of(text(MsgRole.USER, "天气")));
        recorder.recordSuccess(snapshot, text(MsgRole.ASSISTANT, "晴天"), 6);
        recorder.recordFailure(snapshot, new IllegalStateException("失去连接"), 7);
        Msg actual = Msg.builder().role(MsgRole.ASSISTANT).content(TextBlock.builder().text("晴天").build())
                .usage(new ChatUsage(50, 0, 0.1)).build();
        recorder.recordSuccess(snapshot, actual, 8);

        List<LlmCallLog> rows = records(4);
        assertThat(rows).extracting(LlmCallLog::getTotalTokens).containsExactly(4, 0, 0, 50);
        assertThat(JSON.parseObject(rows.get(1).getParsedOutput()).getBoolean("usageAvailable")).isFalse();
        assertThat(JSON.parseObject(rows.get(3).getParsedOutput()).getBoolean("usageAvailable")).isTrue();
        verify(metrics).recordCall("WORKER", "agent", "model", 6L, true, 0L);
        verify(metrics).recordCall("WORKER", "agent", "model", 7L, false, 0L);
        verify(metrics).recordCall("WORKER", "agent", "model", 8L, true, 50L);
    }

    @Test
    void excludesOnlyCurrentUserAndContiguousTrailingToolsByPosition() {
        Msg user = text(MsgRole.USER, "天气");
        List<Msg> source = List.of(user, result("old", "旧资料"), user, text(MsgRole.ASSISTANT, "重新查询"),
                result("a", "新结果甲"), result("b", "新结果乙"));
        var snapshot = capture(source);
        assertThat(snapshot.userInput()).isEqualTo("天气");
        var history = JSON.parseArray(snapshot.historyContext());
        assertThat(history).hasSize(3);
        assertThat(history.getJSONObject(0).getString("content")).isEqualTo("天气");
        assertThat(history.getJSONObject(1).getString("content")).contains("旧资料");
        assertThat(history.getJSONObject(2).getString("content")).isEqualTo("重新查询");
        assertThat(JSON.parseArray(snapshot.toolResultsJson())).hasSize(2);
        assertThat(snapshot.toolResultsJson()).contains("新结果甲", "新结果乙").doesNotContain("旧资料");
        assertThat(capture(List.of(user, result("a", "前轮"), user)).toolResultsJson()).isNull();
        assertThat(capture(List.of(user)).historyContext()).isNull();
    }

    @Test
    void boundsEscapedJsonAndRetainsRecentHistoryWithoutEditingMessages() {
        String longText = "\"\\\n广州😃".repeat(5000);
        List<Msg> messages = new ArrayList<>();
        List<ToolUseBlock> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            messages.add(text(MsgRole.ASSISTANT, "历史" + i + longText));
            calls.add(new ToolUseBlock("call" + i, "weather", Map.of("city", longText)));
        }
        messages.add(text(MsgRole.USER, longText));
        messages.add(text(MsgRole.ASSISTANT, "最新回复"));
        for (int i = 0; i < 10; i++) {
            messages.add(result("id" + i, longText));
        }
        var snapshot = capture(List.copyOf(messages));
        Msg answer = Msg.builder().role(MsgRole.ASSISTANT).content(new ArrayList<>(calls)).build();
        recorder.recordSuccess(snapshot, answer, 1);
        LlmCallLog row = records(1).get(0);
        assertThat(row.getUserInput().length()).isLessThanOrEqualTo(20_000);
        for (String json : List.of(row.getHistoryContext(), row.getToolResults(), row.getToolCalls())) {
            assertThat(json.length()).isLessThanOrEqualTo(20_000);
            assertThat(JSON.parseArray(json)).isNotEmpty();
        }
        assertThat(row.getHistoryContext()).contains("最新回复").doesNotContain("历史0");
        assertThat(JSON.parseArray(row.getToolResults()).getJSONObject(0).getString("id")).isEqualTo("id0");
        assertThat(JSON.parseArray(row.getToolCalls()).getJSONObject(0).getJSONObject("args")
                .getBoolean("truncated")).isTrue();
        assertThat(messages.get(10).getTextContent()).isEqualTo(longText);
        assertThat(calls.get(0).getInput().get("city")).isEqualTo(longText);
    }

    private V6LlmCallRecorder.ReasoningSnapshot capture(List<Msg> messages) {
        return recorder.captureInput(2, "sub-1", "agent", "model", null, messages);
    }

    private List<LlmCallLog> records(int count) {
        ArgumentCaptor<LlmCallLog> captor = ArgumentCaptor.forClass(LlmCallLog.class);
        verify(repository, times(count)).insert(captor.capture());
        return captor.getAllValues();
    }

    private static Msg text(MsgRole role, String text) {
        return Msg.builder().role(role).content(TextBlock.builder().text(text).build()).build();
    }

    private static Msg result(String id, String text) {
        return Msg.builder().role(MsgRole.TOOL)
                .content(ToolResultBlock.of(id, "weather", TextBlock.builder().text(text).build())).build();
    }
}
