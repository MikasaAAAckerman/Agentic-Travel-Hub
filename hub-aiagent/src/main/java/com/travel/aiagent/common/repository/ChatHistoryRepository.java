package com.travel.aiagent.common.repository;

import com.travel.aiagent.common.domain.ChatHistoryCompactDO;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 聊天记录 Repository —— 用 JdbcTemplate 操作 {@code user_chat_history} 与
 * {@code user_chat_history_compact}。
 *
 * <p>写入模型是"两段式"：
 * <ol>
 *   <li>{@link #openRound} —— 请求进入时调用，用户输入一存在就先落一行，拿回 id</li>
 *   <li>{@link #closeRound} —— 收尾时补 final_reply，带 {@code final_reply IS NULL} 守卫，保证只写一次</li>
 * </ol>
 *
 * <p>这样 {@code llm_call_log.chat_history_id} 在执行期间就已经可用，不需要"先领号"或回填。
 */
@Repository
@Slf4j
public class ChatHistoryRepository {

    private final JdbcTemplate jdbcTemplate;

    public ChatHistoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ═══════════════════════════════════════════════════════════
    // 写
    // ═══════════════════════════════════════════════════════════

    /**
     * 开一轮：用户输入已存在，先落一次。
     *
     * <p>仅相同用户、窗口、输入允许复用同一链路；冲突时不得改变已有记录的归属。
     *
     * @return 本轮对话 id（即 chat_id）；写库失败返回 null（**不阻塞主流程**，记忆丢了比请求失败好）
     */
    public Long openRound(String userId, String sessionId, String traceId, String userInput) {
        String sql = """
                INSERT INTO user_chat_history (user_id, session_id, trace_id, user_input)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (trace_id) DO UPDATE SET trace_id = EXCLUDED.trace_id
                WHERE user_chat_history.user_id = EXCLUDED.user_id
                  AND user_chat_history.session_id = EXCLUDED.session_id
                  AND user_chat_history.user_input = EXCLUDED.user_input
                RETURNING id
                """;
        try {
            return jdbcTemplate.queryForObject(sql, Long.class, userId, sessionId, traceId, userInput);
        } catch (DataAccessException e) {
            log.error("[ChatHistory] 开轮写入失败 | userId={} | sessionId={} | traceId={}", userId, sessionId, traceId, e);
            return null;
        }
    }

    /**
     * 收一轮：补最终回复。
     *
     * <p>守卫 {@code final_reply IS NULL}：重复收尾不会覆盖第一次的结果。
     *
     * @return true = 本次写入成功；false = 已经写过（或不存在）
     */
    public boolean closeRound(Long chatId, String finalReply, String finishReason,
                              int inputToken, int outputToken) {
        if (chatId == null) {
            return false;
        }
        String sql = """
                UPDATE user_chat_history
                SET final_reply = ?, finish_reason = ?, input_token = ?, output_token = ?, finished_at = now()
                WHERE id = ? AND final_reply IS NULL
                """;
        try {
            int rows = jdbcTemplate.update(sql, finalReply, finishReason, inputToken, outputToken, chatId);
            if (rows == 0) {
                log.warn("[ChatHistory] 收轮被跳过（已经写过 final_reply）| chatId={}", chatId);
            }
            return rows > 0;
        } catch (DataAccessException e) {
            log.error("[ChatHistory] 收轮写入失败 | chatId={}", chatId, e);
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 读
    // ═══════════════════════════════════════════════════════════

    /**
     * 最近 N 轮可见记录（倒序取，调用方如需正序自行反转）。
     *
     * <p>{@code final_reply IS NOT NULL}：半截记录（用户说了话但系统挂了）不参与上下文。
     */
    public List<ChatHistoryDO> findRecentVisible(String userId, String sessionId, int limit) {
        String sql = """
                SELECT * FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND final_reply IS NOT NULL AND compacted_by IS NULL
                ORDER BY id DESC LIMIT ?
                """;
        return jdbcTemplate.query(sql, historyRowMapper, userId, sessionId, limit);
    }

    /** 某用户 + 某窗口的全部可见记录（正序） */
    public List<ChatHistoryDO> findVisible(String userId, String sessionId) {
        String sql = """
                SELECT * FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND final_reply IS NOT NULL AND compacted_by IS NULL
                ORDER BY id
                """;
        return jdbcTemplate.query(sql, historyRowMapper, userId, sessionId);
    }

    /** 某用户 + 某窗口的全部摘要（正序） */
    public List<ChatHistoryCompactDO> findCompacts(String userId, String sessionId) {
        String sql = "SELECT * FROM user_chat_history_compact WHERE user_id = ? AND session_id = ? ORDER BY begin_id, id";
        return jdbcTemplate.query(sql, compactRowMapper, userId, sessionId);
    }

    public record HistorySnapshot(List<ChatHistoryCompactDO> summaries, List<ChatHistoryDO> rounds) {}

    /** 约束溯源只取同窗口已完成的用户原话，压缩过的轮次也可回查，不把摘要当证据。 */
    public List<String> constraintInputs(String userId, String sessionId, long beforeId) {
        return jdbcTemplate.queryForList("""
                SELECT user_input FROM (
                    SELECT id, user_input FROM user_chat_history
                    WHERE user_id = ? AND session_id = ? AND id < ?
                      AND finish_reason IN ('FINISH', 'CLARIFY') AND final_reply IS NOT NULL
                    ORDER BY id DESC LIMIT 24
                ) recent ORDER BY id
                """, String.class, userId, sessionId, beforeId);
    }

    /** 两次查询共享同一个数据库快照，避免压缩提交恰好落在两次读取之间。摘要区间右端不含。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public HistorySnapshot readHistory(String userId, String sessionId, long beforeId) {
        List<ChatHistoryCompactDO> summaries = jdbcTemplate.query("""
                SELECT * FROM user_chat_history_compact
                WHERE user_id = ? AND session_id = ? AND end_id <= ?
                ORDER BY begin_id, id
                """, compactRowMapper, userId, sessionId, beforeId);
        List<ChatHistoryDO> rounds = jdbcTemplate.query("""
                SELECT * FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND id < ? AND compacted_by IS NULL
                  AND finish_reason IN ('FINISH', 'CLARIFY') AND final_reply IS NOT NULL
                ORDER BY id
                """, historyRowMapper, userId, sessionId, beforeId);
        return new HistorySnapshot(summaries, rounds);
    }

    /** 可见原文中**最早**的 N 条（压缩只吃前缀，保证摘要永远排在最前） */
    public List<ChatHistoryDO> findVisibleOldest(String userId, String sessionId, int limit) {
        String sql = """
                SELECT * FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND final_reply IS NOT NULL AND compacted_by IS NULL
                ORDER BY id ASC LIMIT ?
                """;
        return jdbcTemplate.query(sql, historyRowMapper, userId, sessionId, limit);
    }

    /** 可见原文条数（压缩时用来判断"能压多少、要留多少"） */
    public int countVisible(String userId, String sessionId) {
        String sql = """
                SELECT COUNT(*) FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND final_reply IS NOT NULL AND compacted_by IS NULL
                """;
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, userId, sessionId);
        return count != null ? count : 0;
    }

    /** 可见记录的 token 合计 —— 压缩触发用 */
    public int sumVisibleTokens(String userId, String sessionId) {
        String sql = """
                SELECT COALESCE(SUM(input_token + output_token), 0) FROM user_chat_history
                WHERE user_id = ? AND session_id = ? AND final_reply IS NOT NULL AND compacted_by IS NULL
                """;
        Integer sum = jdbcTemplate.queryForObject(sql, Integer.class, userId, sessionId);
        return sum != null ? sum : 0;
    }

    /**
     * 落一次压缩：先插摘要、再标记遮蔽，两者同一事务。
     *
     * <p>标记行数与覆盖轮数不符（说明期间被别的线程压过）就抛异常回滚，
     * 避免留下"有摘要、原文没遮蔽"的孤儿记录。
     *
     * @return 新摘要的 id
     */
    @Transactional
    public long saveCompaction(String userId, String sessionId, List<ChatHistoryDO> covered, String content) {
        long beginId = covered.get(0).getId();
        long endId = covered.get(covered.size() - 1).getId() + 1;
        long compactId = insertSummary(userId, sessionId, content, beginId, endId, covered.size());

        // 精确标记模型看到的轮次，不能连带遮蔽区间内被过滤或迟到收尾的请求。
        Long[] ids = covered.stream().map(ChatHistoryDO::getId).toArray(Long[]::new);
        int rows = jdbcTemplate.update("""
                UPDATE user_chat_history SET compacted_by = ?, compacted_at = now()
                WHERE user_id = ? AND session_id = ? AND id = ANY (?::bigint[])
                  AND compacted_by IS NULL AND final_reply IS NOT NULL
                """, compactId, userId, sessionId, ids);
        if (rows != covered.size()) {
            throw new IllegalStateException("待压缩轮次已变化，回滚本次压缩");
        }
        return compactId;
    }

    /** 摘要不原地覆盖。按旧摘要 ID 做并发校验，换绑原文并移除被替代的摘要，任一步不符均回滚。 */
    @Transactional
    public void mergeSummaries(String userId, String sessionId, List<ChatHistoryCompactDO> old, String content) {
        Long[] ids = old.stream().map(ChatHistoryCompactDO::getId).toArray(Long[]::new);
        int count = old.stream().mapToInt(ChatHistoryCompactDO::getCoveredRounds).sum();
        int removed = jdbcTemplate.update("""
                DELETE FROM user_chat_history_compact
                WHERE user_id = ? AND session_id = ? AND id = ANY (?::bigint[])
                """, userId, sessionId, ids);
        if (removed != old.size()) {
            throw new IllegalStateException("待合并摘要已变化，回滚本次合并");
        }
        long endId = old.stream().mapToLong(ChatHistoryCompactDO::getEndId).max().orElseThrow();
        long newId = insertSummary(userId, sessionId, content, old.get(0).getBeginId(), endId, count);
        int rebound = jdbcTemplate.update("""
                UPDATE user_chat_history SET compacted_by = ?
                WHERE user_id = ? AND session_id = ? AND compacted_by = ANY (?::bigint[])
                """, newId, userId, sessionId, ids);
        if (rebound != count) {
            throw new IllegalStateException("摘要覆盖的原文数量不符，回滚本次合并");
        }
    }

    private long insertSummary(String userId, String sessionId, String content, long beginId, long endId, int count) {
        String insertSql = """
                INSERT INTO user_chat_history_compact (user_id, session_id, content, begin_id, end_id, covered_rounds)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """;
        Long compactId = jdbcTemplate.queryForObject(insertSql, Long.class,
                userId, sessionId, content, beginId, endId, count);
        if (compactId == null) {
            throw new IllegalStateException("插入摘要失败，未返回 id");
        }

        return compactId;
    }

    /** 清空某个用户下指定对话窗口的记录（先删摘要再删原文，避免悬挂的 compacted_by） */
    @Transactional
    public void clearSession(String userId, String sessionId) {
        jdbcTemplate.update("DELETE FROM user_chat_history_compact WHERE user_id = ? AND session_id = ?", userId, sessionId);
        jdbcTemplate.update("DELETE FROM user_chat_history WHERE user_id = ? AND session_id = ?", userId, sessionId);
    }

    // ═══════════════════════════════════════════════════════════
    // RowMapper
    // ═══════════════════════════════════════════════════════════

    private final RowMapper<ChatHistoryDO> historyRowMapper = (ResultSet rs, int rowNum) -> ChatHistoryDO.builder()
            .id(rs.getLong("id"))
            .userId(rs.getString("user_id"))
            .sessionId(rs.getString("session_id"))
            .traceId(rs.getString("trace_id"))
            .userInput(rs.getString("user_input"))
            .finalReply(rs.getString("final_reply"))
            .finishReason(rs.getString("finish_reason"))
            .inputToken(rs.getInt("input_token"))
            .outputToken(rs.getInt("output_token"))
            .compactedBy(nullableLong(rs, "compacted_by"))
            .compactedAt(toLocalDateTime(rs.getTimestamp("compacted_at")))
            .createdAt(toLocalDateTime(rs.getTimestamp("created_at")))
            .finishedAt(toLocalDateTime(rs.getTimestamp("finished_at")))
            .build();

    private final RowMapper<ChatHistoryCompactDO> compactRowMapper = (ResultSet rs, int rowNum) ->
            ChatHistoryCompactDO.builder()
                    .id(rs.getLong("id"))
                    .userId(rs.getString("user_id"))
                    .sessionId(rs.getString("session_id"))
                    .content(rs.getString("content"))
                    .beginId(rs.getLong("begin_id"))
                    .endId(rs.getLong("end_id"))
                    .coveredRounds(rs.getInt("covered_rounds"))
                    .createdAt(toLocalDateTime(rs.getTimestamp("created_at")))
                    .build();

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
