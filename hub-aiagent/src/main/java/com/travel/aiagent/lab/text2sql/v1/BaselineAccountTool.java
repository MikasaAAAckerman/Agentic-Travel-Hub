package com.travel.aiagent.lab.text2sql.v1;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 方案一（底线止血）：固定参数客户查询工具。
 *
 * <p>使用 {@link FunctionToolCallback} 将 {@link AccountSearchReq} 直接作为顶层输入 Schema：
 * <ul>
 *   <li>彻底规避 Maven 未开启 {@code -parameters} 时参数名退化为 {@code arg0} 的问题</li>
 *   <li>配合 {@code @JsonIgnoreProperties(ignoreUnknown = false)}，顶层出现任意未定义字段直接反序列化拒斥，绝不静默丢条件</li>
 *   <li>刻意<b>不实现</b> {@code IAgentTool}，避免污染旅游主链路的 {@code WorkerService}</li>
 * </ul>
 */
@Slf4j
@Component
public class BaselineAccountTool {

    public static final String TOOL_NAME = "listMyAccountsBaseline";
    public static final String CTX_USER_ID = "userId";
    public static final String CTX_TRACE_ID = "traceId";

    /**
     * 显式允许的入参字段白名单：Spring AI 默认 JsonParser 会静默忽略未知字段，必须在入口显式拦截
     */
    private static final Set<String> ALLOWED_FIELDS =
            Set.of("companyName", "industry", "city", "createdAfter", "limit");

    private static final String TOOL_DESCRIPTION = """
            【固定字段客户查询工具（只读）】
            仅支持查询当前登录用户自己名下的客户基础信息（crm_account 表）。
            支持且仅支持以下 4 个筛选条件（至少填写一个，禁止全空查询）：
            1. companyName：公司名模糊匹配
            2. industry：所属行业匹配
            3. city：所在城市精确匹配
            4. createdAfter：客户创建起始日期（yyyy-MM-dd）
            
            【严格能力边界】
            本工具不支持按合同金额、支付金额、订单日期、签约额等合同/交易字段筛选，也不支持跨表关联或统计汇总！
            如果用户要求按合同金额、支付金额等未支持维度过滤，禁止去掉条件后调用本工具查全表兜底，必须直接回复用户“当前工具暂不支持该维度筛选”。
            """;

    private final LabCrmReadRepository repository;
    private final LabQueryResultHandleStore handleStore;
    private final ToolCallback toolCallback;

    public BaselineAccountTool(LabCrmReadRepository repository, LabQueryResultHandleStore handleStore) {
        this.repository = repository;
        this.handleStore = handleStore;
        ToolCallback inner = FunctionToolCallback
                .builder(TOOL_NAME, this::execute)
                .description(TOOL_DESCRIPTION)
                .inputType(AccountSearchReq.class)
                .build();
        this.toolCallback = new StrictUnknownFieldRejectingCallback(inner, ALLOWED_FIELDS);
    }

    /**
     * 装饰器：实测验证 Spring AI 1.1.x 底层 JsonParser 会忽略未定义字段，导致“静默丢条件”。
     * 因此在进入 {@link FunctionToolCallback} 前先用白名单逐键核查，发现未知键直接 Fail-Fast 返回错误。
     */
    private static final class StrictUnknownFieldRejectingCallback implements ToolCallback {

        private final ToolCallback delegate;
        private final Set<String> allowedFields;

        private StrictUnknownFieldRejectingCallback(ToolCallback delegate, Set<String> allowedFields) {
            this.delegate = delegate;
            this.allowedFields = allowedFields;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            String err = validateInputKeys(toolInput);
            return err != null ? JSON.toJSONString(err) : delegate.call(toolInput);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            String err = validateInputKeys(toolInput);
            return err != null ? JSON.toJSONString(err) : delegate.call(toolInput, toolContext);
        }

        private String validateInputKeys(String toolInput) {
            if (toolInput == null || toolInput.isBlank()) {
                return null;
            }
            JSONObject obj;
            try {
                obj = JSON.parseObject(toolInput);
            } catch (Exception e) {
                return "ERROR_INVALID_JSON: 工具入参 JSON 解析失败：" + e.getMessage();
            }
            if (obj == null) {
                return null;
            }
            List<String> unknown = obj.keySet().stream()
                    .filter(k -> !allowedFields.contains(k))
                    .sorted()
                    .toList();
            if (!unknown.isEmpty()) {
                log.warn("[Lab-v1] 拦截大模型幻觉/越界过滤字段 | unknown={} | allowed={}", unknown, allowedFields);
                return "ERROR_UNSUPPORTED_FILTER: 当前固定工具不支持筛选字段 " + unknown
                        + "，仅允许 " + allowedFields + "。严禁去掉条件重试全表，请直接告知用户不支持该条件。";
            }
            return null;
        }
    }

    public ToolCallback asToolCallback() {
        return toolCallback;
    }

    public String execute(AccountSearchReq req, ToolContext toolContext) {

        String userId = extractRequiredContext(toolContext, CTX_USER_ID);
        String traceId = extractOptionalContext(toolContext, CTX_TRACE_ID);

        if (req == null || !req.hasAtLeastOneFilter()) {
            return "ERROR_EMPTY_FILTER: 至少必须提供一个有效筛选条件（companyName / industry / city / createdAfter），禁止空条件全表查询。";
        }

        List<AccountSummaryVO> rows;
        String appliedFilters = describeAppliedFilters(req);
        try {
            rows = repository.listAccounts(userId, req);
        } catch (IllegalArgumentException e) {
            return "ERROR_INVALID_ARG: " + e.getMessage();
        }

        handleStore.save(traceId, userId, appliedFilters, rows);
        log.info("[Lab-v1] listMyAccountsBaseline 执行完成 | traceId={} | userId={} | filters={} | count={}",
                traceId, userId, appliedFilters, rows.size());

        // 回传给 LLM 的是结构化摘要（含真实生效条件与脱敏公司列表，不含完整 PII）
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "OK");
        payload.put("appliedFilters", appliedFilters);
        payload.put("resultCount", rows.size());
        payload.put("resultHandleTraceId", traceId);
        payload.put("preview", rows.stream()
                .map(r -> Map.of(
                        "companyName", r.companyName(),
                        "industry", r.industry(),
                        "city", r.city(),
                        "createdAt", r.createdAt() != null ? r.createdAt().toString() : ""
                ))
                .toList());
        return JSON.toJSONString(payload);
    }

    private static String extractRequiredContext(ToolContext toolContext, String key) {
        if (toolContext == null || toolContext.getContext() == null) {
            throw new IllegalStateException("缺少认证上下文 ToolContext(" + key + ")，拒绝执行查询");
        }
        Object val = toolContext.getContext().get(key);
        if (val == null || val.toString().isBlank()) {
            throw new IllegalStateException("缺少认证身份字段 " + key + "，拒绝执行查询");
        }
        return val.toString();
    }

    private static String extractOptionalContext(ToolContext toolContext, String key) {
        if (toolContext == null || toolContext.getContext() == null) {
            return "";
        }
        Object val = toolContext.getContext().get(key);
        return val == null ? "" : val.toString();
    }

    private static String describeAppliedFilters(AccountSearchReq req) {
        List<String> parts = new ArrayList<>();
        if (req.getCompanyName() != null && !req.getCompanyName().isBlank()) {
            parts.add("companyName~" + req.getCompanyName().trim());
        }
        if (req.getIndustry() != null && !req.getIndustry().isBlank()) {
            parts.add("industry~" + req.getIndustry().trim());
        }
        if (req.getCity() != null && !req.getCity().isBlank()) {
            parts.add("city=" + req.getCity().trim());
        }
        if (req.getCreatedAfter() != null && !req.getCreatedAfter().isBlank()) {
            parts.add("createdAfter>=" + req.getCreatedAfter().trim());
        }
        parts.add("limit=" + req.effectiveLimit());
        String sql = String.join(", ", parts);
        log.info("拼接的SQL为：{}", sql);
        return sql;
    }
}
