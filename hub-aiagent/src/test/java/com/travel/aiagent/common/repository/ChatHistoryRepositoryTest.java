package com.travel.aiagent.common.repository;

import com.travel.aiagent.common.domain.ChatHistoryCompactDO;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 校验数据库操作边界及回滚条件，不连接外部数据库。 */
class ChatHistoryRepositoryTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ChatHistoryRepository repository = new ChatHistoryRepository(jdbc);

    @Test
    void duplicateTraceCannotReassignOwnerOrChangeInput() {
        repository.openRound("u", "s", "trace", "问题");
        verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("WHERE user_chat_history.user_id = EXCLUDED.user_id")
                        && sql.contains("user_chat_history.session_id = EXCLUDED.session_id")
                        && sql.contains("user_chat_history.user_input = EXCLUDED.user_input")
                        && !sql.contains("SET user_id")),
                eq(Long.class), eq("u"), eq("s"), eq("trace"), eq("问题"));
    }

    @Test
    void historyQueriesUseExclusiveUpperBoundAndSameOwner() {
        repository.readHistory("u", "s", 18L);
        verify(jdbc).query(argThat((String sql) -> sql.contains("user_id = ? AND session_id = ? AND end_id <= ?")
                && sql.contains("ORDER BY begin_id")), any(RowMapper.class), eq("u"), eq("s"), eq(18L));
        verify(jdbc).query(argThat((String sql) -> sql.contains("user_id = ? AND session_id = ? AND id < ?")
                && sql.contains("finish_reason IN ('FINISH', 'CLARIFY')") && sql.contains("compacted_by IS NULL")),
                any(RowMapper.class), eq("u"), eq("s"), eq(18L));
    }

    @Test
    void compressionMarksExactIdsAndRejectsLostUpdate() {
        var covered = List.of(ChatHistoryDO.builder().id(2L).build(), ChatHistoryDO.builder().id(7L).build());
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("u"), eq("s"), eq("摘要"), eq(2L), eq(8L), eq(2)))
                .thenReturn(12L);
        assertThatThrownBy(() -> repository.saveCompaction("u", "s", covered, "摘要"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("轮次已变化");
        verify(jdbc).update(contains("id = ANY"), eq(12L), eq("u"), eq("s"), eq(new Long[]{2L, 7L}));
    }

    @Test
    void mergeMustOwnEverySegmentAndRebindEveryRound() {
        var old = List.of(ChatHistoryCompactDO.builder().id(11L).beginId(1L).endId(5L).coveredRounds(2).build(),
                ChatHistoryCompactDO.builder().id(9L).beginId(5L).endId(10L).coveredRounds(3).build());
        when(jdbc.update(contains("DELETE FROM user_chat_history_compact"), eq("u"), eq("s"), eq(new Long[]{11L, 9L})))
                .thenReturn(1, 2);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("u"), eq("s"), eq("合并"), eq(1L), eq(10L), eq(5)))
                .thenReturn(42L);
        assertThatThrownBy(() -> repository.mergeSummaries("u", "s", old, "合并")).hasMessageContaining("摘要已变化");
        assertThatThrownBy(() -> repository.mergeSummaries("u", "s", old, "合并")).hasMessageContaining("原文数量不符");
        verify(jdbc).update(contains("compacted_by = ANY"), eq(42L), eq("u"), eq("s"), eq(new Long[]{11L, 9L}));
    }
}
