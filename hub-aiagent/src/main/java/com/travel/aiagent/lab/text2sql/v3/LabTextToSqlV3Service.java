package com.travel.aiagent.lab.text2sql.v3;

import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupOutcome;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.QueryResultChunk;
import com.travel.aiagent.lab.text2sql.v2.StrictToolCallbacks;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 方案三（v3 自由 Text-to-SQL + AST 重写 + PG RLS）沙箱服务。
 *
 * <p>动态从 {@link LabV3SchemaCatalog} 读取数据库视图与列注释喂入 Prompt，
 * 复用 {@link StrictToolCallbacks} 与 {@link ResultHandleStore} 形成完整安全闭环。
 */
@Slf4j
@Service
public class LabTextToSqlV3Service {

    private static final String SYSTEM_PROMPT_TEMPLATE = """
            你是一名精通 PostgreSQL 的企业 CRM 数据分析师（v3 受控 Text-to-SQL 模式）。
            今天的日期是 %s（处理“今年”“过去一周”等相对时间以此为准）。
            
            【可用数据库安全视图（动态从数据库元数据实时读取）】
            %s
            【业务口径字典】
            - 客户名称模糊匹配请用 ILIKE 或 LIKE '%%关键词%%'，多个备选条件直接用括号和 OR 一次写全，例如：(a.company_name LIKE '%%南%%' OR a.company_name LIKE '%%粤%%')，不要分成两次调工具！
            - “合同金额”在 v_crm_contract_safe.amount_wan，单位是【万元】（例如 10 万填 10，100w 填 100）。
            - “历史支付金额”在 v_crm_account_safe.paid_amount，单位是【元】。
            - 若用户提及“大客户”“高潜力”等未在库里定义门槛的黑话，不要臆造金额门槛，请先按明确条件查询并在回答末尾坦诚说明未对模糊词设硬门槛。
            - 禁止查 email（视图已剔除），禁止用 SELECT * 或 t.*，显式列出需要展示的列名。
            - 如遇视图中完全不存在的业务概念或被 AST 拒绝且无法满足的条件，如实告知用户不支持，不要编造结果。
            """;

    private final ChatClient workerClient;
    private final LabV3SchemaCatalog schemaCatalog;
    private final ResultHandleStore handleStore;
    private final ToolCallback[] strictToolCallbacks;

    public LabTextToSqlV3Service(
            @Qualifier("workerClient") ChatClient workerClient,
            LabV3SchemaCatalog schemaCatalog,
            SafeSqlAnalyticsTool safeSqlAnalyticsTool,
            ResultHandleStore handleStore) {
        this.workerClient = workerClient;
        this.schemaCatalog = schemaCatalog;
        this.handleStore = handleStore;
        this.strictToolCallbacks = StrictToolCallbacks.from(safeSqlAnalyticsTool);
    }

    public ChatOutcome chat(String userId, String question) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("X-Lab-User-Id 不能为空");
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }

        String traceId = "lab-v3-" + UUID.randomUUID().toString().substring(0, 8);
        String schemaBlock = schemaCatalog.getSchemaPromptBlock();
        String systemPrompt = SYSTEM_PROMPT_TEMPLATE.formatted(LocalDate.now(), schemaBlock);

        log.info("[Lab-v3] 收到自由 Text-to-SQL 请求 | traceId={} | userId={} | question={}", traceId, userId, question);

        String answer = workerClient.prompt()
                .system(systemPrompt)
                .user(question)
                .toolCallbacks(strictToolCallbacks)
                .toolContext(Map.of(
                        SafeSqlAnalyticsTool.CTX_USER_ID, userId,
                        SafeSqlAnalyticsTool.CTX_TRACE_ID, traceId
                ))
                .call()
                .content();

        LookupOutcome lookup = handleStore.getAuthorized(traceId, userId);
        List<QueryResultChunk> chunks = lookup.result() != null ? lookup.result().chunks() : List.of();
        int totalReturned = chunks.stream().mapToInt(c -> c.rows().size()).sum();
        String sqlSummary = chunks.stream()
                .map(c -> "[Step " + c.stepIndex() + "] " + c.appliedFilters())
                .collect(Collectors.joining(" ; "));

        return new ChatOutcome(
                traceId,
                userId,
                answer,
                !chunks.isEmpty(),
                chunks.size(),
                totalReturned,
                sqlSummary
        );
    }

    public LookupOutcome getAuthorizedResult(String traceId, String currentUserId) {
        return handleStore.getAuthorized(traceId, currentUserId);
    }

    public String getCurrentSchemaText() {
        return schemaCatalog.getSchemaPromptBlock();
    }

    public record ChatOutcome(
            String traceId,
            String userId,
            String answer,
            boolean hasResultHandle,
            int chunkCount,
            int resultCount,
            String appliedFilters
    ) {
    }
}
