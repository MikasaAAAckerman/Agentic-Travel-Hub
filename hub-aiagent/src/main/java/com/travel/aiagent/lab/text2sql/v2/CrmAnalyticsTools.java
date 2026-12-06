package com.travel.aiagent.lab.text2sql.v2;

import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.lab.text2sql.v2.DslQueryCompiler.CompiledQuery;
import com.travel.aiagent.lab.text2sql.v2.DslRequests.FilterCondition;
import com.travel.aiagent.lab.text2sql.v2.DslRequests.MetricSpec;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.QueryResultChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * v2 领域工具大类：纯正 Spring AI 声明式 {@code @Tool} 写法。
 *
 * <p>一个大类内按职责切分多个细粒度工具，内部零 {@code FunctionToolCallback} 样板代码；
 * 防未知字段静默丢弃的能力由注册入口的 {@link StrictToolCallbacks#from(Object...)} 统一织入。
 */
@Slf4j
@Component
public class CrmAnalyticsTools {

    public static final String CTX_USER_ID = "userId";
    public static final String CTX_TRACE_ID = "traceId";

    private final DslQueryCompiler compiler;
    private final CrmDslRepository repository;
    private final ResultHandleStore handleStore;

    public CrmAnalyticsTools(
            DslQueryCompiler compiler,
            CrmDslRepository repository,
            ResultHandleStore handleStore) {
        this.compiler = compiler;
        this.repository = repository;
        this.handleStore = handleStore;
    }

    @Tool(
            name = "queryCrmRecords",
            description = """
                    【受控结构化明细查询工具（只读）】
                    通过 Query DSL 查询当前登录用户名下的客户或合同明细（支持多条件组合过滤、排序、分页）。
                    
                    可选视图 entity：
                    1. ACCOUNT（客户单表）：支持字段 id, companyName, industry, city, paidAmount(历史支付元), lastPaidAt, mobile(脱敏), createdAt
                    2. ACCOUNT_CONTRACT（客户+合同联合宽表，INNER JOIN 仅包含已签合同企业）：额外支持 contractNo, contractTitle, amountWan(合同金额/万元), signedAt, contractStatus
                    
                    【使用规则】
                    - 如果用户明确要看全部记录（例如“帮我查全部签约企业”），确保选对视图（如 ACCOUNT_CONTRACT）后传 filters=[] 且 allowEmptyFilters=true，绝不会拖全表。
                    - 如果用户提到了字典里不存在的过滤维度，禁止私自省略条件！必须按原意传出或拒答，若工具返回 ERROR_UNKNOWN_FIELD 请核对可用字段，确实没有则如实告知用户不支持。
                    - 禁止查询 email 等敏感受限字段。
                    """
    )
    public String queryCrmRecords(
            @ToolParam(description = "查询视图：ACCOUNT 或 ACCOUNT_CONTRACT") String entity,
            @ToolParam(required = false, description = "过滤条件列表；操作符支持 EQ/NE/GT/GTE/LT/LTE/LIKE/IN/BETWEEN/IS_NOT_NULL") List<FilterCondition> filters,
            @ToolParam(required = false, description = "需要返回的逻辑字段列表；不传则使用视图默认列；禁止传 email") List<String> selectFields,
            @ToolParam(required = false, description = "排序字段名（如 amountWan、signedAt、paidAmount）") String sortBy,
            @ToolParam(required = false, description = "排序方向：ASC 或 DESC，默认 DESC") String sortDir,
            @ToolParam(required = false, description = "仅当用户明确要求无条件查看全部数据时传 true，默认 false") Boolean allowEmptyFilters,
            @ToolParam(required = false, description = "最大返回条数 1~50，默认 20") Integer limit,
            ToolContext toolContext) {
        log.info("  ");
        return executeAndRecord("DETAIL", entity, toolContext, () ->
                compiler.compileDetailQuery(
                        requireContext(toolContext, CTX_USER_ID),
                        entity, filters, selectFields, sortBy, sortDir, allowEmptyFilters, limit));
    }

    @Tool(
            name = "aggregateCrmMetrics",
            description = """
                    【受控聚合统计工具（只读）】
                    当用户需要统计总数、求和、平均值、最大值、或按行业/城市/状态分组汇总时使用本工具（在数据库全量扫描聚合，不被 LIMIT 截断）。
                    
                    可选视图 entity：ACCOUNT 或 ACCOUNT_CONTRACT。
                    groupByFields 支持分组的字段：companyName, industry, city, contractStatus（全表总计时传 []）。
                    metrics 示例：[{"func":"COUNT","field":"contractNo","alias":"contractCount"}, {"func":"SUM","field":"amountWan","alias":"totalAmountWan"}]
                    """
    )
    public String aggregateCrmMetrics(
            @ToolParam(description = "统计视图：ACCOUNT 或 ACCOUNT_CONTRACT") String entity,
            @ToolParam(required = false, description = "分组字段列表（如 [\"industry\"]）；求总计可传空列表 []") List<String> groupByFields,
            @ToolParam(description = "至少一个聚合指标：func(COUNT/SUM/AVG/MAX/MIN)、field、alias") List<MetricSpec> metrics,
            @ToolParam(required = false, description = "前置过滤条件列表") List<FilterCondition> filters,
            @ToolParam(required = false, description = "当统计全部记录且确实无过滤条件时传 true") Boolean allowEmptyFilters,
            @ToolParam(required = false, description = "按第一个指标排序方向：ASC 或 DESC，默认 DESC") String sortDir,
            @ToolParam(required = false, description = "返回分组上限 1~50，默认 20") Integer limit,
            ToolContext toolContext) {

        return executeAndRecord("AGGREGATE", entity, toolContext, () ->
                compiler.compileAggregateQuery(
                        requireContext(toolContext, CTX_USER_ID),
                        entity, groupByFields, metrics, filters, allowEmptyFilters, sortDir, limit));
    }

    private String executeAndRecord(String mode, String rawEntity, ToolContext toolContext,
                                    Supplier<CompiledQuery> compileAction) {
        String userId = requireContext(toolContext, CTX_USER_ID);
        String traceId = optionalContext(toolContext, CTX_TRACE_ID);

        CompiledQuery compiled;
        try {
            compiled = compileAction.get();
        } catch (IllegalArgumentException e) {
            log.warn("[Lab-v2] DSL 校验拒斥 | traceId={} | mode={} | err={}", traceId, mode, e.getMessage());
            return "ERROR_DSL_REJECTED: " + e.getMessage();
        }

        CrmDslRepository.ExecutionResult exec = repository.execute(compiled);
        String normalizedEntity = CrmEntity.parseOrThrow(rawEntity).name();

        handleStore.append(traceId, userId, new QueryResultChunk(
                0,
                mode,
                normalizedEntity,
                compiled.appliedFiltersDesc(),
                exec.totalCount(),
                exec.columns(),
                exec.rows(),
                Instant.now()
        ));

        log.info("[Lab-v2] 执行完成 | mode={} | traceId={} | userId={} | total={} | returned={} | filters={}",
                mode, traceId, userId, exec.totalCount(), exec.rows().size(), compiled.appliedFiltersDesc());

        // 回传给 LLM：真实条件 + 命中总数 + 脱敏行（不暴露 mobile 列到 LLM 预览，防 PII 泄露；聚合结果全量给模型推理）
        List<Map<String, Object>> llmSafeRows = exec.rows().stream()
                .map(row -> stripPhoneForLlm(row))
                .toList();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "OK");
        resp.put("mode", mode);
        resp.put("entity", normalizedEntity);
        resp.put("appliedFilters", compiled.appliedFiltersDesc());
        resp.put("totalCount", exec.totalCount());
        resp.put("returnedCount", llmSafeRows.size());
        resp.put("rows", llmSafeRows);
        return JSON.toJSONString(resp);
    }

    private static Map<String, Object> stripPhoneForLlm(Map<String, Object> row) {
        if (!row.containsKey("mobile")) {
            return row;
        }
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.remove("mobile");
        return copy;
    }

    private static String requireContext(ToolContext toolContext, String key) {
        if (toolContext == null || toolContext.getContext() == null) {
            throw new IllegalStateException("缺少认证上下文 ToolContext(" + key + ")，拒绝执行查询");
        }
        Object val = toolContext.getContext().get(key);
        if (val == null || val.toString().isBlank()) {
            throw new IllegalStateException("缺少认证身份字段 " + key + "，拒绝执行查询");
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
