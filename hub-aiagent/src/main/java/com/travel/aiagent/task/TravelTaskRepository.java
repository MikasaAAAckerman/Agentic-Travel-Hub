package com.travel.aiagent.task;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 行程清单的写和给前端的读。身份用参数绑定，并在同一事务里打开 RLS。
 */
@Repository
public class TravelTaskRepository {

    static final List<String> STATUSES = List.of("PENDING", "ACCEPTED", "REJECTED", "VISITED");

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transaction;

    public TravelTaskRepository(
            @Value("${travel-task.writer.url}") String url,
            @Value("${travel-task.writer.username}") String username,
            @Value("${travel-task.writer.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, username, password);
        dataSource.setDriverClassName("org.postgresql.Driver");
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public List<TravelTaskRow> list(String userId, String sessionId) {
        return transaction.execute(status -> listInTransaction(userId, sessionId));
    }

    private List<TravelTaskRow> listInTransaction(String userId, String sessionId) {
        bind(userId, sessionId);
        List<TravelTaskRow> tasks = jdbcTemplate.query(
                """
                        SELECT id, chat_id, seq, destination, planned_date, status
                        FROM user_travel_task
                        WHERE user_id = ? AND session_id = ?
                        ORDER BY seq, id
                        """,
                taskRowMapper(),
                userId,
                sessionId);
        for (TravelTaskRow task : tasks) {
            task.details().addAll(jdbcTemplate.query(
                    """
                            SELECT poi_name, detail_summary
                            FROM user_travel_task_detail
                            WHERE task_id = ?
                            ORDER BY id
                            """,
                    (rs, rowNum) -> new DetailRow(rs.getString("poi_name"), rs.getString("detail_summary")),
                    task.id()));
        }
        return tasks;
    }

    public int replacePending(String userId, String sessionId, Long chatId, String traceId, List<TaskDraft> drafts) {
        Integer count = transaction.execute(status ->
                replacePendingInTransaction(userId, sessionId, chatId, traceId, drafts));
        return count == null ? 0 : count;
    }

    private int replacePendingInTransaction(String userId, String sessionId, Long chatId,
                                            String traceId, List<TaskDraft> drafts) {
        bind(userId, sessionId);
        List<Long> pendingIds = jdbcTemplate.queryForList(
                """
                        SELECT id FROM user_travel_task
                        WHERE user_id = ? AND session_id = ? AND status = 'PENDING'
                        """,
                Long.class,
                userId,
                sessionId);
        if (!pendingIds.isEmpty()) {
            String marks = String.join(",", pendingIds.stream().map(id -> "?").toList());
            jdbcTemplate.update(
                    "DELETE FROM user_travel_task_detail WHERE task_id IN (" + marks + ")",
                    pendingIds.toArray());
            jdbcTemplate.update(
                    """
                            DELETE FROM user_travel_task
                            WHERE user_id = ? AND session_id = ? AND status = 'PENDING'
                            """,
                    userId,
                    sessionId);
        }
        int seq = 1;
        for (TaskDraft draft : drafts) {
            Long id = jdbcTemplate.queryForObject(
                    """
                            INSERT INTO user_travel_task
                                (user_id, session_id, chat_id, trace_id, seq, destination, planned_date, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')
                            RETURNING id
                            """,
                    Long.class,
                    userId,
                    sessionId,
                    chatId,
                    traceId,
                    seq++,
                    draft.destination(),
                    blankToNull(draft.plannedDate()));
            for (DetailDraft detail : draft.details()) {
                jdbcTemplate.update(
                        """
                                INSERT INTO user_travel_task_detail (task_id, poi_name, detail_summary, raw_source)
                                VALUES (?, ?, ?, ?)
                                """,
                        id,
                        detail.poiName(),
                        blankToNull(detail.detailSummary()),
                        blankToNull(detail.rawSource()));
            }
        }
        return drafts.size();
    }

    public StatusChange changeStatus(String userId, String sessionId, Long taskId, String destination, String status) {
        return transaction.execute(statusTx -> changeStatusInTransaction(userId, sessionId, taskId, destination, status));
    }

    private StatusChange changeStatusInTransaction(String userId, String sessionId, Long taskId, String destination, String status) {
        if (!STATUSES.contains(status)) {
            return StatusChange.invalid("状态只能是 PENDING、ACCEPTED、REJECTED、VISITED");
        }
        bind(userId, sessionId);
        List<TravelTaskRow> matches;
        if (taskId != null) {
            matches = jdbcTemplate.query(
                    """
                            SELECT id, chat_id, seq, destination, planned_date, status
                            FROM user_travel_task
                            WHERE id = ? AND user_id = ? AND session_id = ?
                            """,
                    taskRowMapper(),
                    taskId,
                    userId,
                    sessionId);
        } else {
            matches = jdbcTemplate.query(
                    """
                            SELECT id, chat_id, seq, destination, planned_date, status
                            FROM user_travel_task
                            WHERE user_id = ? AND session_id = ? AND destination = ?
                            ORDER BY id
                            """,
                    taskRowMapper(),
                    userId,
                    sessionId,
                    destination);
        }
        if (matches.isEmpty()) {
            return StatusChange.missing("当前窗口没有匹配的行程");
        }
        if (matches.size() > 1) {
            return StatusChange.ambiguous(matches);
        }
        TravelTaskRow target = matches.get(0);
        jdbcTemplate.update(
                """
                        UPDATE user_travel_task
                        SET status = ?, updated_at = now()
                        WHERE id = ? AND user_id = ? AND session_id = ?
                        """,
                status,
                target.id(),
                userId,
                sessionId);
        return StatusChange.updated(target.destination(), status);
    }

    public StatusChange delete(String userId, String sessionId, Long taskId, String destination) {
        return transaction.execute(status -> deleteInTransaction(userId, sessionId, taskId, destination));
    }

    private StatusChange deleteInTransaction(String userId, String sessionId, Long taskId, String destination) {
        bind(userId, sessionId);
        List<TravelTaskRow> matches;
        if (taskId != null) {
            matches = jdbcTemplate.query(
                    """
                            SELECT id, chat_id, seq, destination, planned_date, status
                            FROM user_travel_task
                            WHERE id = ? AND user_id = ? AND session_id = ?
                            """,
                    taskRowMapper(),
                    taskId,
                    userId,
                    sessionId);
        } else {
            matches = jdbcTemplate.query(
                    """
                            SELECT id, chat_id, seq, destination, planned_date, status
                            FROM user_travel_task
                            WHERE user_id = ? AND session_id = ? AND destination = ?
                            ORDER BY id
                            """,
                    taskRowMapper(),
                    userId,
                    sessionId,
                    destination);
        }
        if (matches.isEmpty()) {
            return StatusChange.missing("当前窗口没有匹配的行程");
        }
        if (matches.size() > 1) {
            return StatusChange.ambiguous(matches);
        }
        TravelTaskRow target = matches.get(0);
        jdbcTemplate.update("DELETE FROM user_travel_task WHERE id = ? AND user_id = ? AND session_id = ?",
                target.id(), userId, sessionId);
        return StatusChange.updated(target.destination(), "DELETED");
    }

    private void bind(String userId, String sessionId) {
        jdbcTemplate.queryForObject("SELECT set_config(?, ?, true)", String.class, "app.current_user_id", userId);
        jdbcTemplate.queryForObject("SELECT set_config(?, ?, true)", String.class, "app.current_session_id", sessionId);
    }

    private static org.springframework.jdbc.core.RowMapper<TravelTaskRow> taskRowMapper() {
        return (rs, rowNum) -> {
            long rawChatId = rs.getLong("chat_id");
            Long chatId = rs.wasNull() ? null : rawChatId;
            return new TravelTaskRow(
                    rs.getLong("id"),
                    chatId,
                    rs.getInt("seq"),
                    rs.getString("destination"),
                    rs.getString("planned_date"),
                    rs.getString("status"),
                    new ArrayList<>());
        };
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record DetailRow(String poiName, String detailSummary) {
    }

    public record TravelTaskRow(
            long id,
            Long chatId,
            int seq,
            String destination,
            String plannedDate,
            String status,
            List<DetailRow> details) {
    }

    public record TaskDraft(String destination, String plannedDate, List<DetailDraft> details) {
    }

    public record DetailDraft(String poiName, String detailSummary, String rawSource) {
    }

    public record StatusChange(String kind, String message, List<TravelTaskRow> candidates) {
        static StatusChange updated(String destination, String status) {
            return new StatusChange("UPDATED", destination + " → " + status, List.of());
        }

        static StatusChange missing(String message) {
            return new StatusChange("MISSING", message, List.of());
        }

        static StatusChange ambiguous(List<TravelTaskRow> candidates) {
            return new StatusChange("AMBIGUOUS", "有多条同名行程，需要用户指定", candidates);
        }

        static StatusChange invalid(String message) {
            return new StatusChange("INVALID", message, List.of());
        }

        public boolean needsClarify() {
            return "AMBIGUOUS".equals(kind);
        }
    }
}
