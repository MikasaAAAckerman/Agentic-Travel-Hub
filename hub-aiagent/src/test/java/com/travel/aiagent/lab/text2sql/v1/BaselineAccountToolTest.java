package com.travel.aiagent.lab.text2sql.v1;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("方案一（底线止血）BaselineAccountTool 攻防单测")
class BaselineAccountToolTest {

    @Test
    @DisplayName("顶层 Schema 扁平直接暴露筛选字段，不得暴露 creatorId / userId / toolContext / tempUUID")
    void toolSchemaDoesNotExposeInternalContextOrCreatorId() {
        LabCrmReadRepository repo = mock(LabCrmReadRepository.class);
        BaselineAccountTool tool = new BaselineAccountTool(repo, new LabQueryResultHandleStore());

        ToolCallback callback = tool.asToolCallback();
        String schema = callback.getToolDefinition().inputSchema();

        assertThat(schema).contains("companyName", "industry", "city", "createdAfter", "limit");
        assertThat(schema).doesNotContain("arg0", "creatorId", "userId", "toolContext", "tempUUID", "sql");
    }

    @Test
    @DisplayName("大模型编造未定义字段（如 contractAmount / creatorId）时，必须 Fail-Fast 拒斥，禁止静默丢条件")
    void rejectsHallucinatedUnknownFilterFieldInsteadOfSilentDrop() {
        LabCrmReadRepository repo = mock(LabCrmReadRepository.class);
        BaselineAccountTool tool = new BaselineAccountTool(repo, new LabQueryResultHandleStore());
        ToolCallback callback = tool.asToolCallback();

        ToolContext ctx = new ToolContext(Map.of(
                BaselineAccountTool.CTX_USER_ID, "user-a",
                BaselineAccountTool.CTX_TRACE_ID, "trace-1"
        ));

        String raw = callback.call("{\"city\":\"广州\",\"contractAmount\":100,\"creatorId\":\"user-b\"}", ctx);
        String result = JSON.parseObject(raw, String.class);

        assertThat(result)
                .startsWith("ERROR_UNSUPPORTED_FILTER")
                .contains("contractAmount")
                .contains("creatorId");
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("模型传空条件 {} 试图全表拖库时，必须被拦截且不查库")
    void rejectsEmptyFilterQuery() {
        LabCrmReadRepository repo = mock(LabCrmReadRepository.class);
        BaselineAccountTool tool = new BaselineAccountTool(repo, new LabQueryResultHandleStore());
        ToolCallback callback = tool.asToolCallback();

        ToolContext ctx = new ToolContext(Map.of(
                BaselineAccountTool.CTX_USER_ID, "user-a",
                BaselineAccountTool.CTX_TRACE_ID, "trace-2"
        ));

        String raw = callback.call("{}", ctx);
        String result = JSON.parseObject(raw, String.class);

        assertThat(result).startsWith("ERROR_EMPTY_FILTER");
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("缺少后端认证 ToolContext(userId) 时直接拒绝执行")
    void rejectsMissingAuthenticatedUserContext() {
        LabCrmReadRepository repo = mock(LabCrmReadRepository.class);
        BaselineAccountTool tool = new BaselineAccountTool(repo, new LabQueryResultHandleStore());
        ToolCallback callback = tool.asToolCallback();

        assertThatThrownBy(() -> callback.call(
                "{\"city\":\"广州\"}", new ToolContext(Map.of())))
                .isInstanceOf(RuntimeException.class);

        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("合法查询：真实明细通过 Claim-Check 存入 HandleStore，回给 LLM 的预览不含手机号/邮箱")
    void storesMaskedRowsInClaimCheckAndReturnsNonPiiSummaryToLlm() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicReference<String> capturedSql = new AtomicReference<>();
        AtomicReference<Object[]> capturedParams = new AtomicReference<>();

        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            capturedSql.set(inv.getArgument(0));
            Object[] raw = new Object[inv.getArguments().length - 2];
            System.arraycopy(inv.getArguments(), 2, raw, 0, raw.length);
            capturedParams.set(raw);
            return List.of(new AccountSummaryVO(
                    1L, "星辰云智科技有限公司", "人工智能", "广州",
                    AccountSummaryVO.maskMobile("13800138001"), LocalDate.of(2026, 3, 15)));
        });

        LabCrmReadRepository repo = new LabCrmReadRepository(jdbc);
        LabQueryResultHandleStore handleStore = new LabQueryResultHandleStore();
        BaselineAccountTool tool = new BaselineAccountTool(repo, handleStore);
        ToolCallback callback = tool.asToolCallback();

        ToolContext ctx = new ToolContext(Map.of(
                BaselineAccountTool.CTX_USER_ID, "user-a",
                BaselineAccountTool.CTX_TRACE_ID, "trace-ok"
        ));

        String rawResp = callback.call("{\"city\":\"广州\",\"limit\":50}", ctx);

        // 1. SQL 必须带死 creator_id = ?、禁止 SELECT *、禁用 email、强制 LIMIT <= 20
        assertThat(capturedSql.get())
                .doesNotContain("*")
                .doesNotContain("email")
                .contains("WHERE creator_id = ?")
                .contains("AND city = ?")
                .contains("LIMIT ?");
        assertThat(capturedParams.get()).containsExactly("user-a", "广州", 20);

        // 2. Claim-Check 后端结果已存入且手机号脱敏
        var stored = handleStore.get("trace-ok").orElseThrow();
        assertThat(stored.userId()).isEqualTo("user-a");
        assertThat(stored.rows()).hasSize(1);
        assertThat(stored.rows().get(0).maskedMobile()).isEqualTo("138****8001");

        // 3. 回给大模型的 JSON 不包含手机号与邮箱，且清晰回显 appliedFilters
        String unwrapped = JSON.parseObject(rawResp, String.class);
        JSONObject llmJson = JSON.parseObject(unwrapped);
        assertThat(llmJson.getString("status")).isEqualTo("OK");
        assertThat(llmJson.getIntValue("resultCount")).isEqualTo(1);
        assertThat(llmJson.getString("appliedFilters")).contains("city=广州");
        assertThat(unwrapped).doesNotContain("13800138001").doesNotContain("138****8001").doesNotContain("email");
    }

    @Test
    @DisplayName("createdAfter 非法日期格式显式报错，绝不静默忽略条件")
    void rejectsMalformedCreatedAfterDate() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        LabCrmReadRepository repo = new LabCrmReadRepository(jdbc);
        BaselineAccountTool tool = new BaselineAccountTool(repo, new LabQueryResultHandleStore());
        ToolCallback callback = tool.asToolCallback();

        ToolContext ctx = new ToolContext(Map.of(
                BaselineAccountTool.CTX_USER_ID, "user-a",
                BaselineAccountTool.CTX_TRACE_ID, "trace-bad-date"
        ));

        String raw = callback.call("{\"createdAfter\":\"上周\"}", ctx);
        String result = JSON.parseObject(raw, String.class);

        assertThat(result).startsWith("ERROR_INVALID_ARG");
        verifyNoInteractions(jdbc);
    }
}
