package com.travel.aiagent.common.memory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.travel.aiagent.common.domain.ChatHistoryCompactDO;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.repository.ChatHistoryRepository.HistorySnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("ChatCompactionService：只压最老前缀、保留最近几轮")
class ChatCompactionServiceTest {

    private ChatHistoryRepository repository;
    private StubService service;

    /** 覆写 callModel，避免 mock ChatClient 的流式 API */
    static class StubService extends ChatCompactionService {
        String reply = "用户要避开海鲜；已确认 3 家餐厅。";
        final List<String> prompts = new ArrayList<>();

        StubService(ChatHistoryRepository repository) {
            super(repository, mock(ChatClient.class));
        }

        @Override
        protected String callModel(String prompt) {
            prompts.add(prompt);
            return reply;
        }
    }

    @BeforeEach
    void setUp() {
        repository = mock(ChatHistoryRepository.class);
        service = new StubService(repository);
    }

    private static List<ChatHistoryDO> rounds(int n) {
        List<ChatHistoryDO> list = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            list.add(ChatHistoryDO.builder()
                    .id((long) i)
                    .userInput("u" + i)
                    .finalReply("a" + i)
                    .build());
        }
        return list;
    }

    private static List<ChatHistoryCompactDO> summaries(int n) {
        return LongStream.range(0, n).mapToObj(i -> ChatHistoryCompactDO.builder()
                .id(i + 1).beginId(i * 2 + 1).endId(i * 2 + 3).coveredRounds(2)
                .content("历史摘要" + i).build()).toList();
    }

    @Test
    @DisplayName("按当前轮次读取同一快照，无法确定边界或读取失败时只使用当前输入")
    void loadBusinessHistory() {
        var recent = rounds(7).subList(4, 7);
        when(repository.readHistory("u", "s", 8L)).thenReturn(new HistorySnapshot(summaries(2), recent));
        var history = service.loadHistory("u", "s", 8L);
        assertThat(history.summary()).isEqualTo("历史摘要0\n\n历史摘要1");
        assertThat(history.rounds()).containsExactlyElementsOf(recent);
        when(repository.readHistory("u", "s", 9L)).thenThrow(new IllegalStateException("查询失败"));
        assertThat(service.loadHistory("u", "s", 9L).rounds()).isEmpty();
        assertThat(service.loadHistory("u", "s", null).rounds()).isEmpty();
    }

    @Test
    @DisplayName("消费量不触发业务压缩，历史正文超预算才压前缀并参考旧摘要")
    void compactOnlyConversationText() {
        var recent = rounds(12).subList(2, 12);
        recent.get(0).setInputToken(100000);
        when(repository.readHistory("u", "s", Long.MAX_VALUE)).thenReturn(new HistorySnapshot(summaries(1), recent));
        service.compactHistory("u", "s");
        assertThat(service.prompts).isEmpty();
        recent.get(9).setFinalReply("长".repeat(ChatCompactionService.THRESHOLD_TOKENS));
        service.compactHistory("u", "s");
        assertThat(service.prompts).singleElement().asString().contains("历史摘要0", "u3", "a5").doesNotContain("u6", "长长长");
        verify(repository).saveCompaction("u", "s", recent.subList(0, 3), service.reply);
    }

    @ParameterizedTest
    @CsvSource({"增量,400", "合并,1200"})
    @DisplayName("去除首尾空白后恰好达到上限，完整保存摘要")
    void acceptsExactLimit(String stage, int limit) {
        var old = summaries(stage.equals("合并") ? ChatCompactionService.MAX_SUMMARIES : 0);
        var recent = rounds(ChatCompactionService.MAX_VISIBLE_ROUNDS + 1);
        when(repository.readHistory("u", "s", Long.MAX_VALUE)).thenReturn(new HistorySnapshot(old, recent));
        String text = "摘".repeat(limit);
        service.reply = "\n" + text + "　";
        service.compactHistory("u", "s");
        if (old.isEmpty()) {
            verify(repository).saveCompaction(eq("u"), eq("s"), anyList(), eq(text));
        } else {
            verify(repository).mergeSummaries(eq("u"), eq("s"), anyList(), eq(text));
        }
    }

    @ParameterizedTest
    @CsvSource({"增量,400,401", "合并,1200,1201", "增量,400,0", "合并,1200,0"})
    @DisplayName("空摘要和超长摘要只告警一次，不泄露正文、不改动数据库")
    void rejectsInvalidSummary(String stage, int limit, int length) {
        var old = summaries(stage.equals("合并") ? ChatCompactionService.MAX_SUMMARIES : 0);
        when(repository.readHistory("u", "s", Long.MAX_VALUE)).thenReturn(
                new HistorySnapshot(old, rounds(ChatCompactionService.MAX_VISIBLE_ROUNDS + 1)));
        service.reply = length > 0 ? "私".repeat(length) : (old.isEmpty() ? null : " \n　");
        Logger logger = (Logger) LoggerFactory.getLogger(ChatCompactionService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            service.compactHistory("u", "s");
            assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(event ->
                    assertThat(event.getFormattedMessage()).contains(stage + "摘要" + (length == 0 ? "为空" : "超长"),
                            "userId=u", "sessionId=s", "actual=" + length, "limit=" + limit).doesNotContain("私"));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
        assertThat(service.prompts).hasSize(1);
        verify(repository).readHistory("u", "s", Long.MAX_VALUE);
        verifyNoMoreInteractions(repository);
    }

    @Test
    @DisplayName("摘要到达上限时只合并最早一批，空摘要和并发冲突不影响业务")
    void mergeOnlyOldPrefix() {
        var all = summaries(ChatCompactionService.MAX_SUMMARIES);
        when(repository.readHistory("u", "s", Long.MAX_VALUE)).thenReturn(new HistorySnapshot(all, List.of()));
        service.reply = " ";
        service.compactHistory("u", "s");
        verify(repository, never()).mergeSummaries(anyString(), anyString(), anyList(), anyString());
        service.reply = "合并后的早期历史";
        org.mockito.Mockito.doThrow(new IllegalStateException("并发冲突")).when(repository)
                .mergeSummaries("u", "s", all.subList(0, 4), service.reply);
        assertThatCode(() -> service.compactHistory("u", "s")).doesNotThrowAnyException();
        verify(repository).mergeSummaries("u", "s", all.subList(0, 4), service.reply);
        assertThat(service.prompts.get(1)).contains("历史摘要0", "历史摘要3").doesNotContain("历史摘要4");
    }

    @Test
    @DisplayName("token 与轮数都没超 -> 什么都不做")
    void belowBothThresholdsDoesNothing() {
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(ChatCompactionService.THRESHOLD_TOKENS);
        when(repository.countVisible(anyString(), anyString())).thenReturn(ChatCompactionService.MAX_VISIBLE_ROUNDS);

        service.compactIfNeeded("u1", "s1");

        verify(repository, never()).saveCompaction(anyString(), anyString(), anyList(), anyString());
    }

    @Test
    @DisplayName("token 很低但轮数超了 -> 照样压缩（token 汇总失败时的兜底）")
    void overRoundsTriggersCompaction() {
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(100);
        when(repository.countVisible(anyString(), anyString())).thenReturn(40);
        when(repository.findVisibleOldest(eq("u1"), eq("s1"), eq(ChatCompactionService.MAX_COMPACT_ROUNDS)))
                .thenReturn(rounds(ChatCompactionService.MAX_COMPACT_ROUNDS));
        when(repository.saveCompaction(anyString(), anyString(), anyList(), anyString())).thenReturn(7L);

        service.compactIfNeeded("u1", "s1");

        verify(repository).findVisibleOldest("u1", "s1", ChatCompactionService.MAX_COMPACT_ROUNDS);
        verify(repository).saveCompaction(eq("u1"), eq("s1"), anyList(), anyString());
    }

    @Test
    @DisplayName("可压轮次不足（要保留最近 4 轮）-> 跳过，不压")
    void keepsRecentRounds() {
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(9000);
        // 可见 5 轮，保留 4 轮 -> 只可压 1 轮 < 最少 2 轮
        when(repository.countVisible(anyString(), anyString())).thenReturn(5);

        service.compactIfNeeded("u1", "s1");

        verify(repository, never()).saveCompaction(anyString(), anyString(), anyList(), anyString());
    }

    @Test
    @DisplayName("超过阈值 -> 压最早的一半（10 轮留 4，可压 6，压 3）")
    void compactsOldestHalf() {
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(9000);
        when(repository.countVisible(anyString(), anyString())).thenReturn(10);
        when(repository.findVisibleOldest(eq("u1"), eq("s1"), eq(3))).thenReturn(rounds(3));
        when(repository.saveCompaction(anyString(), anyString(), anyList(), anyString())).thenReturn(42L);

        service.compactIfNeeded("u1", "s1");

        verify(repository).findVisibleOldest("u1", "s1", 3);
        verify(repository).saveCompaction(eq("u1"), eq("s1"), anyList(), eq("用户要避开海鲜；已确认 3 家餐厅。"));
    }

    @Test
    @DisplayName("模型返回空摘要 -> 不写库，保留原文")
    void blankSummaryIsDiscarded() {
        service.reply = "   ";
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(9000);
        when(repository.countVisible(anyString(), anyString())).thenReturn(10);
        when(repository.findVisibleOldest(anyString(), anyString(), anyInt())).thenReturn(rounds(3));

        service.compactIfNeeded("u1", "s1");

        verify(repository, never()).saveCompaction(anyString(), anyString(), anyList(), anyString());
    }

    @Test
    @DisplayName("写库异常 -> 吞掉，不向调用方抛")
    void writeFailureIsSwallowed() {
        when(repository.sumVisibleTokens(anyString(), anyString())).thenReturn(9000);
        when(repository.countVisible(anyString(), anyString())).thenReturn(10);
        when(repository.findVisibleOldest(anyString(), anyString(), anyInt())).thenReturn(rounds(3));
        when(repository.saveCompaction(anyString(), anyString(), anyList(), anyString()))
                .thenThrow(new IllegalStateException("并发压缩"));

        assertThatCode(() -> service.compactIfNeeded("u1", "s1")).doesNotThrowAnyException();
    }
}
