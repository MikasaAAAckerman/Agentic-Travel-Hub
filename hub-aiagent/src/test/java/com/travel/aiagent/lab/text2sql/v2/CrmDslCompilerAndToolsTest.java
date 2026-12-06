package com.travel.aiagent.lab.text2sql.v2;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.travel.aiagent.lab.text2sql.v2.DslQueryCompiler.CompiledQuery;
import com.travel.aiagent.lab.text2sql.v2.DslRequests.FilterCondition;
import com.travel.aiagent.lab.text2sql.v2.DslRequests.MetricSpec;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("方案二（v2 受控 Query DSL）编译器、工具与 IDOR 防护单测")
class CrmDslCompilerAndToolsTest {

    private final FieldCatalog catalog = new FieldCatalog();
    private final DslQueryCompiler compiler = new DslQueryCompiler(catalog);

    @Test
    @DisplayName("StrictToolCallbacks 自动扫描 @Tool 大类生成扁平真实 Schema 并拒斥未知顶层键")
    void strictToolCallbacksWrapsDeclarativeToolsAndRejectsUnknownKeys() {
        CrmDslRepository repo = mock(CrmDslRepository.class);
        CrmAnalyticsTools tools = new CrmAnalyticsTools(compiler, repo, new InMemoryResultHandleStore());

        ToolCallback[] callbacks = StrictToolCallbacks.from(tools);
        assertThat(callbacks).hasSize(2);

        ToolCallback detailCb = java.util.Arrays.stream(callbacks)
                .filter(c -> "queryCrmRecords".equals(c.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        String schema = detailCb.getToolDefinition().inputSchema();
        assertThat(schema).contains("entity", "filters", "selectFields", "allowEmptyFilters", "limit");
        assertThat(schema).doesNotContain("toolContext", "arg0", "creatorId");

        ToolContext ctx = new ToolContext(Map.of(
                CrmAnalyticsTools.CTX_USER_ID, "user-a",
                CrmAnalyticsTools.CTX_TRACE_ID, "t-1"
        ));
        String raw = detailCb.call("{\"entity\":\"ACCOUNT\",\"unknownHackKey\":123}", ctx);
        String msg = JSON.parseObject(raw, String.class);
        assertThat(msg).startsWith("ERROR_UNSUPPORTED_PARAM").contains("unknownHackKey");
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("跨表 ACCOUNT_CONTRACT 查询合同>100w 与今年签约日期，强制注入双表 creator_id=?")
    void compilesCrossTableContractQueryWithMandatoryTenantFilters() {
        List<FilterCondition> filters = List.of(
                FilterCondition.builder().field("amountWan").op("GT").value("100").build(),
                FilterCondition.builder().field("signedAt").op("GTE").value("2026-01-01").build()
        );

        CompiledQuery compiled = compiler.compileDetailQuery(
                "user-a", "ACCOUNT_CONTRACT", filters,
                List.of("companyName", "contractNo", "amountWan", "signedAt"),
                "amountWan", "DESC", false, 20);

        assertThat(compiled.dataSql())
                .contains("INNER JOIN crm_account a ON c.account_id = a.id AND c.creator_id = a.creator_id")
                .contains("WHERE a.creator_id = ? AND c.creator_id = ?")
                .contains("AND c.amount_wan > ?")
                .contains("AND c.signed_at >= ?")
                .contains("ORDER BY c.amount_wan DESC LIMIT ?");

        assertThat(compiled.dataParams()).containsExactly(
                "user-a", "user-a", new BigDecimal("100"), Date.valueOf("2026-01-01"), 20);
        assertThat(compiled.countSql()).contains("SELECT COUNT(*) FROM crm_contract c INNER JOIN crm_account a");
    }

    @Test
    @DisplayName("Leader 明确查全部签约企业：allowEmptyFilters=true 放行分页；未授权全查仍被拒绝")
    void distinguishesExplicitAllowEmptyFiltersFromAccidentalEmptyQuery() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                compiler.compileDetailQuery("user-a", "ACCOUNT_CONTRACT", List.of(), null, null, null, false, 20))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowEmptyFilters=true");

        CompiledQuery compiled = compiler.compileDetailQuery(
                "user-a", "ACCOUNT_CONTRACT", List.of(), null, null, null, true, 15);
        assertThat(compiled.dataSql()).contains("WHERE a.creator_id = ? AND c.creator_id = ?");
        assertThat(compiled.appliedFiltersDesc()).contains("全量分页浏览(ACCOUNT_CONTRACT)");
    }

    @Test
    @DisplayName("敏感列 email 与未知字段 refundAmount 必须显式拒斥，并返还合法字段清单")
    void rejectsForbiddenEmailColumnAndUnknownField() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                compiler.compileDetailQuery("user-a", "ACCOUNT",
                        List.of(FilterCondition.builder().field("city").op("EQ").value("广州").build()),
                        List.of("companyName", "email"), null, null, false, 20))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("敏感受限列");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                compiler.compileDetailQuery("user-a", "ACCOUNT_CONTRACT",
                        List.of(FilterCondition.builder().field("refundAmount").op("GT").value("10").build()),
                        null, null, null, false, 20))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("refundAmount")
                .hasMessageContaining("amountWan");
    }

    @Test
    @DisplayName("聚合统计支持按 industry 分组计算 COUNT 与 SUM")
    void compilesAggregateGroupByQuery() {
        CompiledQuery compiled = compiler.compileAggregateQuery(
                "user-a", "ACCOUNT_CONTRACT",
                List.of("industry"),
                List.of(
                        MetricSpec.builder().func("COUNT").field("contractNo").alias("contractCount").build(),
                        MetricSpec.builder().func("SUM").field("amountWan").alias("totalAmountWan").build()
                ),
                List.of(), true, "DESC", 20);

        assertThat(compiled.dataSql())
                .contains("COUNT(c.contract_no) AS \"contractCount\"")
                .contains("COALESCE(SUM(c.amount_wan), 0) AS \"totalAmountWan\"")
                .contains("GROUP BY a.industry")
                .contains("ORDER BY COUNT(c.contract_no) DESC LIMIT ?");
        assertThat(compiled.countSql()).isNull();
    }

    @Test
    @DisplayName("IDOR 防护与多步追加：user-b 偷窥 user-a 的 traceId 返回 FORBIDDEN；同 traceId 多步不覆盖")
    void handleStoreEnforcesIdorProtectionAndAppendsMultiStepChunks() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicReference<String> lastSql = new AtomicReference<>();
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            lastSql.set(inv.getArgument(0));
            return List.of(Map.of(
                    "companyName", "星辰云智科技有限公司",
                    "mobile", "138****8001",
                    "amountWan", new BigDecimal("150.00")
            ));
        });
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(1L);

        CrmDslRepository repo = new CrmDslRepository(jdbc);
        InMemoryResultHandleStore store = new InMemoryResultHandleStore();
        CrmAnalyticsTools tools = new CrmAnalyticsTools(compiler, repo, store);

        ToolContext ctx = new ToolContext(Map.of(
                CrmAnalyticsTools.CTX_USER_ID, "user-a",
                CrmAnalyticsTools.CTX_TRACE_ID, "trace-v2-1"
        ));

        String llmJson1 = tools.queryCrmRecords(
                "ACCOUNT_CONTRACT",
                List.of(FilterCondition.builder().field("amountWan").op("GT").value("100").build()),
                List.of("companyName", "mobile", "amountWan"),
                null, null, false, 20, ctx);
        JSONObject parsed1 = JSON.parseObject(llmJson1);
        assertThat(parsed1.getString("status")).isEqualTo("OK");
        // 回给 LLM 的行里已剔除 mobile，但后端句柄保留脱敏手机
        assertThat(llmJson1).doesNotContain("138****8001");

        // 第二步同一 traceId 下再做一次调用，不得覆盖第一步
        tools.queryCrmRecords(
                "ACCOUNT",
                List.of(FilterCondition.builder().field("city").op("EQ").value("广州").build()),
                List.of("companyName"),
                null, null, false, 10, ctx);

        assertThat(store.getAuthorized("trace-v2-1", "user-a").status()).isEqualTo(LookupStatus.FOUND);
        assertThat(store.getAuthorized("trace-v2-1", "user-a").result().chunks()).hasSize(2);
        assertThat(store.getAuthorized("trace-v2-1", "user-a").result().chunks().get(0).rows().get(0))
                .containsEntry("mobile", "138****8001");

        // user-b 跨用户偷窥：直接 FORBIDDEN
        assertThat(store.getAuthorized("trace-v2-1", "user-b").status()).isEqualTo(LookupStatus.FORBIDDEN);
        assertThat(lastSql.get()).contains("WHERE a.creator_id = ?");
    }
}
