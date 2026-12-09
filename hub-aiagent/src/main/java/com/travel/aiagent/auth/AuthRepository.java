package com.travel.aiagent.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/**
 * {@code user_account} 与 {@code user_auth_token}。口令只在登录校验时读出，不向外返回。
 */
@Repository
public class AuthRepository {

    private final JdbcTemplate jdbcTemplate;

    public AuthRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public UserAccount findByUsernameAndPassword(String username, String password) {
        List<UserAccount> rows = jdbcTemplate.query(
                """
                        SELECT id, username, display_name
                        FROM user_account
                        WHERE username = ? AND password = ?
                        """,
                (rs, rowNum) -> new UserAccount(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getString("display_name")),
                username,
                password);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertToken(String token, long userId, Instant expiresAt) {
        jdbcTemplate.update(
                "INSERT INTO user_auth_token (token, user_id, expires_at) VALUES (?, ?, ?)",
                token,
                userId,
                Timestamp.from(expiresAt));
    }

    public UserAccount findByValidToken(String token, Instant now) {
        List<UserAccount> rows = jdbcTemplate.query(
                """
                        SELECT a.id, a.username, a.display_name
                        FROM user_auth_token t
                        JOIN user_account a ON a.id = t.user_id
                        WHERE t.token = ? AND t.expires_at > ?
                        """,
                (rs, rowNum) -> new UserAccount(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getString("display_name")),
                token,
                Timestamp.from(now));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void deleteToken(String token) {
        jdbcTemplate.update("DELETE FROM user_auth_token WHERE token = ?", token);
    }
}
