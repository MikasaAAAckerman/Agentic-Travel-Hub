package com.travel.aiagent.lab.text2sql.v3;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.travel.aiagent.lab.text2sql.v2.InMemoryResultHandleStore;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupStatus;
import com.travel.aiagent.lab.text2sql.v2.StrictToolCallbacks;
import com.travel.aiagent.lab.text2sql.v3.SqlSecurityGuard.GuardedSql;
import com.travel.aiagent.lab.text2sql.v3.V3ReadOnlyExecutor.ExecutionResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("方案三（v3 JSqlParser AST + PG RLS）攻防单测")
class SqlSecurityGuardAndV3Test {

    private final SqlSecurityGuard guard = new SqlSecurityGuard();

    @Test
    @DisplayName("OR 与嵌套布尔组合：自动包裹原 WHERE 括号防止 OR 优先级逃逸，并强制 LIMIT <= 50")
    void rewritesOrConditionsSafelyInsideParenthesesAndEnforcesLimit() {
        String sql = "SELECT a.id, a.company_name, c.amount_wan "
                + "FROM v_crm_account_safe a "
                + "JOIN v_crm_contract_safe c ON c.account_id = a.id "
                + "WHERE (a.city = '广州' AND c.amount_wan > 10) OR (a.city = '上海' AND c.amount_wan > 25) "
                + "LIMIT 999";

        GuardedSql guarded = guard.validateAndRewrite(sql, "user-a");

        assertThat(guarded.referencedViews()).containsExactlyInAnyOrder("v_crm_account_safe", "v_crm_contract_safe");
        assertThat(guarded.safeSql())
                .contains("(a.creator_id = 'user-a' AND c.creator_id = 'user-a')")
                .contains("((a.city = '广州' AND c.amount_wan > 10) OR (a.city = '上海' AND c.amount_wan > 25))")
                .contains("LIMIT 50")
                .doesNotContain("LIMIT 999");
    }

    @Test
    @DisplayName("支持带 COUNT(*) 与 HAVING 的复杂聚合 + NOT EXISTS 子查询透传租户隔离")
    void allowsCountStarHavingAndInjectsTenantInsideSubquery() {
        String sql = "SELECT a.industry, COUNT(*) AS cnt, SUM(c.amount_wan) AS total_wan "
                + "FROM v_crm_account_safe a "
                + "JOIN v_crm_contract_safe c ON c.account_id = a.id "
                + "WHERE NOT EXISTS (SELECT 1 FROM v_crm_contract_safe c2 WHERE c2.account_id = a.id AND c2.status = 'CANCELLED') "
                + "GROUP BY a.industry HAVING SUM(c.amount_wan) > 100";

        GuardedSql guarded = guard.validateAndRewrite(sql, "user-a");

        assertThat(guarded.safeSql())
                .contains("COUNT(*)")
                .contains("a.creator_id = 'user-a'")
                .contains("c.creator_id = 'user-a'")
                .contains("c2.creator_id = 'user-a'")
                .contains("LIMIT 50");
    }

    @Test
    @DisplayName("拦死物理表、系统表、多语句删库、SELECT *、email 列与 pg_sleep 函数")
    void blocksPhysicalTablesMultiStatementsWildcardAndDangerousFunctions() {
        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT id, company_name FROM crm_account", "user-a"))
                .hasMessageContaining("白名单");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT table_name FROM information_schema.tables", "user-a"))
                .hasMessageContaining("Schema");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT id FROM v_crm_account_safe; DROP TABLE crm_account", "user-a"))
                .hasMessageContaining("单条");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "DELETE FROM v_crm_account_safe WHERE id = 1", "user-a"))
                .hasMessageContaining("只读");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT * FROM v_crm_account_safe", "user-a"))
                .hasMessageContaining("SELECT *");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT id, email FROM v_crm_account_safe", "user-a"))
                .hasMessageContaining("敏感字段");

        assertThatThrownBy(() -> guard.validateAndRewrite(
                "SELECT id, pg_sleep(5) FROM v_crm_account_safe", "user-a"))
                .hasMessageContaining("危险函数");
    }

    @Test
    @DisplayName("SafeSqlAnalyticsTool 走 StrictToolCallbacks：AST 拦截失败返回可自纠提示，成功则落入句柄库并防 IDOR")
    void safeSqlToolReturnsSelfCorrectionErrorOnRejectionAndStoresAuthorizedResult() {
        V3ReadOnlyExecutor executor = mock(V3ReadOnlyExecutor.class);
        InMemoryResultHandleStore store = new InMemoryResultHandleStore();
        SafeSqlAnalyticsTool tool = new SafeSqlAnalyticsTool(guard, executor, store);
        ToolCallback callback = StrictToolCallbacks.from(tool)[0];

        ToolContext ctx = new ToolContext(Map.of(
                SafeSqlAnalyticsTool.CTX_USER_ID, "user-a",
                SafeSqlAnalyticsTool.CTX_TRACE_ID, "trace-v3-1"
        ));

        // 1. AST 拒斥时不触碰数据库，明确告诉 LLM 修改原因
        String errResp = JSON.parseObject(callback.call(
                "{\"sql\":\"SELECT * FROM crm_account\"}", ctx), String.class);
        assertThat(errResp).startsWith("ERROR_AST_REJECTED");
        verifyNoInteractions(executor);

        // 2. 合法 OR 查询经 AST 改写后传给 PG RLS 执行器，写入 Claim-Check 句柄并防 user-b 偷窥
        when(executor.executeWithRls(eq("user-a"), anyString())).thenReturn(
                new ExecutionResult(
                        List.of("id", "company_name"),
                        List.of(
                                Map.of("id", 5L, "company_name", "南沙数字物流有限公司"),
                                Map.of("id", 2L, "company_name", "粤海智能制造有限公司")
                        )));

        String okResp = JSON.parseObject(callback.call(
                "{\"sql\":\"SELECT id, company_name FROM v_crm_account_safe WHERE company_name LIKE '%南%' OR company_name LIKE '%粤%'\",\"conditionSummary\":\"名称含南或粤\"}",
                ctx), String.class);

        JSONObject json = JSON.parseObject(okResp);
        assertThat(json.getString("status")).isEqualTo("OK");
        assertThat(json.getString("executedSafeSql")).contains("creator_id = 'user-a'");
        assertThat(json.getIntValue("returnedCount")).isEqualTo(2);

        assertThat(store.getAuthorized("trace-v3-1", "user-a").status()).isEqualTo(LookupStatus.FOUND);
        assertThat(store.getAuthorized("trace-v3-1", "user-b").status()).isEqualTo(LookupStatus.FORBIDDEN);
    }
}
