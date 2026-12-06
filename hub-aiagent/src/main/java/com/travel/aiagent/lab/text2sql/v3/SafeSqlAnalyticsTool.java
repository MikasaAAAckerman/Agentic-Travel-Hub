package com.travel.aiagent.lab.text2sql.v3;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.QueryResultChunk;
import com.travel.aiagent.lab.text2sql.v3.SqlSecurityGuard.GuardedSql;
import com.travel.aiagent.lab.text2sql.v3.V3ReadOnlyExecutor.ExecutionResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v3 自由 Text-to-SQL 工具：大模型生成标准 PostgreSQL {@code SELECT}，
 * 经 {@link SqlSecurityGuard} AST 校验改写 + {@link V3ReadOnlyExecutor} PG RLS 双锁后执行，
 * 结果通过 {@link ResultHandleStore}（Claim-Check）写回前端句柄。
 */
@Slf4j
@Component
public class SafeSqlAnalyticsTool {

    public static final String CTX_USER_ID = "userId";
    public static final String CTX_TRACE_ID = "traceId";

    private final SqlSecurityGuard securityGuard;
    private final V3ReadOnlyExecutor executor;
    private final ResultHandleStore handleStore;

    public SafeSqlAnalyticsTool(
            SqlSecurityGuard securityGuard,
            V3ReadOnlyExecutor executor,
            ResultHandleStore handleStore) {
        this.securityGuard = securityGuard;
        this.executor = executor;
        this.handleStore = handleStore;
    }

    @Tool(
            name = "executeSafeAnalyticsSql",
            description = """
                    【受控 Text-to-SQL 执行器（只读）】
                    直接提交你编写的标准 PostgreSQL SELECT 查询语句（允许自由使用 OR、括号嵌套、(A AND B) OR (C AND D)、JOIN、EXISTS/NOT EXISTS、GROUP BY、HAVING、CTE）。
                    
                    【必须遵守的硬规则】
                    1. 只能查询 System Prompt 中列出的安全视图（v_crm_account_safe / v_crm_contract_safe）。
                    2. 严禁写 SELECT * 或 t.*，必须显式写出需要的列名。
                    3. 严禁查询 email 列，禁止多语句或任何写操作，禁止调用系统函数。
                    4. 行级权限 creator_id 由后端 AST 与 PostgreSQL 内核 RLS 自动兜底隔离，你无需也禁止伪造他人 creator_id。
                    5. 如果返回 ERROR_AST_REJECTED，请仔细阅读拒绝原因并修正 SQL 后重新调用一次。
                    """
    )
    public String executeSafeAnalyticsSql(
            @ToolParam(description = "标准 PostgreSQL 只读 SELECT SQL 语句（禁 SELECT *，只查安全视图）") String sql,
            @ToolParam(required = false, description = "用人话简述你这条 SQL 表达的过滤条件，用于展示给用户核对防跑偏") String conditionSummary,
            ToolContext toolContext) {

        String userId = requireContext(toolContext, CTX_USER_ID);
        String traceId = optionalContext(toolContext, CTX_TRACE_ID);

        GuardedSql guarded;
        try {
            guarded = securityGuard.validateAndRewrite(sql, userId);
        } catch (IllegalArgumentException e) {
            log.warn("[Lab-v3] AST 安检拦截 | traceId={} | rawSql={} | err={}", traceId, sql, e.getMessage());
            return "ERROR_AST_REJECTED: " + e.getMessage() + " 请根据提示修正 SQL 后重试，或如实告知用户无法支持。";
        }

        ExecutionResult result;
        try {
            result = executor.executeWithRls(userId, guarded.safeSql());
        } catch (Exception e) {
            log.warn("[Lab-v3] SQL 执行异常 | traceId={} | safeSql={} | err={}", traceId, guarded.safeSql(), e.getMessage());
            return "ERROR_SQL_EXECUTION: SQL 执行失败（" + e.getMessage() + "），请检查字段名与 PostgreSQL 语法后重试。";
        }

        String desc = (conditionSummary != null && !conditionSummary.isBlank() ? conditionSummary + " | " : "")
                + "AST安全SQL: " + guarded.safeSql();

        handleStore.append(traceId, userId, new QueryResultChunk(
                0,
                "TEXT_TO_SQL_V3",
                String.join(", ", guarded.referencedViews()),
                desc,
                result.rows().size(),
                result.columns(),
                result.rows(),
                Instant.now()
        ));

        log.info("[Lab-v3] 查询成功 | traceId={} | userId={} | rows={} | safeSql={}",
                traceId, userId, result.rows().size(), guarded.safeSql());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "OK");
        payload.put("executedSafeSql", guarded.safeSql());
        payload.put("conditionSummary", conditionSummary == null ? "" : conditionSummary);
        payload.put("returnedCount", result.rows().size());
        payload.put("rows", result.rows());
        return JSON.toJSONString(payload);
    }

    private static String requireContext(ToolContext toolContext, String key) {
        if (toolContext == null || toolContext.getContext() == null) {
            throw new IllegalStateException("缺少认证上下文 ToolContext(" + key + ")");
        }
        Object val = toolContext.getContext().get(key);
        if (val == null || val.toString().isBlank()) {
            throw new IllegalStateException("缺少认证身份字段 " + key);
        }
        return val.toString();
    }

    private static String optionalContext(ToolContext toolContext, String key) {
        if (toolContext == null || toolContext.getContext() == null) {
            return "";
        }
        Object val = toolContext.getContext().get(key);
        return val == null ? "" : val.toString();
    }
}
