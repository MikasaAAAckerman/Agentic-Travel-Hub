package com.travel.aiagent.task.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlSecurityGuardTest {

    private final SqlSecurityGuard guard = new SqlSecurityGuard();

    @Test
    void injectsOwnerWithoutLookingForOrderBy() {
        String sql = guard.validateAndRewrite(
                "SELECT destination, status, detail_text, chat_id, created_at FROM v_travel_task_detail_safe WHERE chat_id < 5",
                "7",
                "session_001");

        assertThat(sql)
                .contains("user_id = '7'")
                .contains("session_id = 'session_001'")
                .contains("chat_id < 5")
                .contains("LIMIT 50")
                .doesNotContain("ORDER BY");
    }

    @Test
    void wrapsExistingOrSoTheTenantPredicateCannotEscape() {
        String sql = guard.validateAndRewrite(
                """
                        SELECT destination FROM v_travel_task_detail_safe
                        WHERE status = 'PENDING' OR status = 'ACCEPTED'
                        """,
                "7",
                "session_001");

        assertThat(sql).contains("(status = 'PENDING' OR status = 'ACCEPTED') AND");
        assertThat(sql).contains("user_id = '7'");
        assertThat(sql).contains("session_id = 'session_001'");
    }

    @Test
    void rejectsStarPhysicalTablesAndWrites() {
        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT * FROM v_travel_task_detail_safe", "7", "session_001"))
                .hasMessageContaining("SELECT *");
        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT destination FROM user_travel_task", "7", "session_001"))
                .hasMessageContaining("白名单");
        assertThatThrownBy(() -> guard.validateAndRewrite(
                "DELETE FROM v_travel_task_detail_safe", "7", "session_001"))
                .hasMessageContaining("SELECT");
        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT destination FROM v_travel_task_detail_safe; SELECT destination FROM v_travel_task_detail_safe",
                "7", "session_001"))
                .hasMessageContaining("单条");
    }

    @Test
    void capsLimit() {
        String sql = guard.validateAndRewrite(
                "SELECT destination FROM v_travel_task_detail_safe LIMIT 1000",
                "7",
                "session_001");
        assertThat(sql).contains("LIMIT 50");
        assertThat(sql).doesNotContain("1000");
    }
}
