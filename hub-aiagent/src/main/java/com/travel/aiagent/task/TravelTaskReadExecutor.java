package com.travel.aiagent.task;

import com.travel.aiagent.task.sql.SqlSecurityGuard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读账号执行已经过 AST 改写的查询。连接是懒的，角色不存在时不影响应用启动。
 */
@Component
public class TravelTaskReadExecutor {

    private final SqlSecurityGuard guard = new SqlSecurityGuard();
    private final JdbcTemplate reader;

    public TravelTaskReadExecutor(
            @Value("${travel-task.reader.url}") String url,
            @Value("${travel-task.reader.username}") String username,
            @Value("${travel-task.reader.password}") String password) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, username, password);
        dataSource.setDriverClassName("org.postgresql.Driver");
        this.reader = new JdbcTemplate(dataSource);
    }

    public String query(String rawSql, String userId, String sessionId) {
        String safeSql = guard.validateAndRewrite(rawSql, userId, sessionId);
        List<Map<String, String>> rows = reader.execute((Connection connection) -> {
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                setConfig(connection, "app.current_user_id", userId);
                setConfig(connection, "app.current_session_id", sessionId);
                List<Map<String, String>> loaded = read(connection, safeSql);
                connection.commit();
                return loaded;
            } catch (Exception failure) {
                connection.rollback();
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failure instanceof java.sql.SQLException sql) {
                    throw sql;
                }
                throw new IllegalStateException(failure);
            } finally {
                connection.setAutoCommit(previous);
            }
        });
        return render(rows);
    }

    private static void setConfig(Connection connection, String key, String value) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT set_config(?, ?, true)")) {
            statement.setString(1, key);
            statement.setString(2, value);
            statement.execute();
        }
    }

    private static List<Map<String, String>> read(Connection connection, String sql) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            ResultSetMetaData meta = resultSet.getMetaData();
            List<Map<String, String>> rows = new ArrayList<>();
            while (resultSet.next()) {
                Map<String, String> row = new LinkedHashMap<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    String cell = resultSet.getString(i);
                    if (cell != null && cell.length() > 500) {
                        cell = cell.substring(0, 500);
                    }
                    row.put(meta.getColumnLabel(i), cell);
                }
                rows.add(row);
            }
            return rows;
        }
    }

    private static String render(List<Map<String, String>> rows) {
        if (rows == null || rows.isEmpty()) {
            return "当前窗口没有匹配的行程。";
        }
        StringBuilder text = new StringBuilder();
        text.append("共 ").append(rows.size()).append(" 条\n");
        for (Map<String, String> row : rows) {
            text.append(row).append('\n');
        }
        return text.toString();
    }
}
