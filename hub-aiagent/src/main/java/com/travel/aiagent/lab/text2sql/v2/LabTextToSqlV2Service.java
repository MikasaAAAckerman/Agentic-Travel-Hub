package com.travel.aiagent.lab.text2sql.v2;

import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupOutcome;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.QueryResultChunk;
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
 * 方案二（v2 受控 Query DSL）沙箱服务。
 *
 * <p>复用现有 {@code workerClient} 与 {@link StrictToolCallbacks#from(Object...)} 公共安全包装，
 * 并通过 {@link ResultHandleStore} 支持同轮多次工具调用追加与 IDOR 权限校验。
 */
@Slf4j
@Service
public class LabTextToSqlV2Service {

    private static final String SYSTEM_PROMPT_TEMPLATE = """
            你是一名严谨的企业 CRM 智能问数助手（v2 受控 Query DSL 模式）。
            今天的日期是 %s（处理“今年”“本月”“过去一星期”等相对时间时以此为准换算为 yyyy-MM-dd）。
            
            【严格规则】
            1. 绝不向用户索要或传递 creatorId / userId；归属身份由后端网关通过 ToolContext 自动锁定。
            2. 不要自己手写 SQL！只能通过 queryCrmRecords 或 aggregateCrmMetrics 提交结构化 Query DSL：
               - 查客户自身属性（支付金额 paidAmount、最近支付 lastPaidAt、城市、行业）用 entity=ACCOUNT；
               - 查合同金额(amountWan 单位万元)、合同标题/编号、签约日期或“已签合同的企业”用 entity=ACCOUNT_CONTRACT；
               - 涉及“多少家”“总金额”“按行业/城市统计”务必调用 aggregateCrmMetrics，不要拿明细条数凑数。
            3. 防静默丢条件铁律：
               - 若用户提了某个过滤条件，严禁擅自删除后用 allowEmptyFilters=true 查全表代替；
               - 只有用户明确要看全部记录（如“查全部签约企业”），才允许 filters=[] 且 allowEmptyFilters=true；
               - 若工具返回 ERROR_DSL_REJECTED 且字段确实不存在（或要求查看 email 邮箱），如实向用户说明系统限制与原因。
            4. 回答中必须只引用工具返回的真实结果与 totalCount，禁止编造未出现的数据或邮箱/手机号。
            """;

    private final ChatClient workerClient;
    private final ResultHandleStore handleStore;
    private final ToolCallback[] strictToolCallbacks;

    public LabTextToSqlV2Service(
            @Qualifier("workerClient") ChatClient workerClient,
            CrmAnalyticsTools crmAnalyticsTools,
            ResultHandleStore handleStore) {
        this.workerClient = workerClient;
        this.handleStore = handleStore;
        this.strictToolCallbacks = StrictToolCallbacks.from(crmAnalyticsTools);
    }

    public ChatOutcome chat(String userId, String question) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("X-Lab-User-Id 不能为空");
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }

        String traceId = "lab-v2-" + UUID.randomUUID().toString().substring(0, 8);
        String systemPrompt = SYSTEM_PROMPT_TEMPLATE.formatted(LocalDate.now());
        log.info("[Lab-v2] 收到沙箱问数请求 | traceId={} | userId={} | question={}", traceId, userId, question);

        log.info("systemprompt = {}", systemPrompt);

        String answer = workerClient.prompt()
                .system(systemPrompt)
                .user(question)
                .toolCallbacks(strictToolCallbacks)
                .toolContext(Map.of(
                        CrmAnalyticsTools.CTX_USER_ID, userId,
                        CrmAnalyticsTools.CTX_TRACE_ID, traceId
                ))
                .call()
                .content();

        LookupOutcome lookup = handleStore.getAuthorized(traceId, userId);
        List<QueryResultChunk> chunks = lookup.result() != null ? lookup.result().chunks() : List.of();
        int totalReturned = chunks.stream().mapToInt(c -> c.rows().size()).sum();
        String filtersSummary = chunks.stream()
                .map(c -> "[Step " + c.stepIndex() + " " + c.mode() + "/" + c.entity() + "] " + c.appliedFilters())
                .collect(Collectors.joining(" ; "));

        return new ChatOutcome(
                traceId,
                userId,
                answer,
                !chunks.isEmpty(),
                chunks.size(),
                totalReturned,
                filtersSummary
        );
    }

    public LookupOutcome getAuthorizedResult(String traceId, String currentUserId) {
        return handleStore.getAuthorized(traceId, currentUserId);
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
