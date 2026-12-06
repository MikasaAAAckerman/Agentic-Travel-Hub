package com.travel.aiagent.lab.text2sql.v1;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 方案 B（v1 底线止血）沙箱服务：直接注入 {@code workerClient} + {@code .tools(...)}，
 * 零耦合旅游主链路 {@code OrchestratorGraph} 与 {@code LocalToolRagChannel}。
 */
@Slf4j
@Service
public class LabTextToSqlV1Service {

    private static final String SYSTEM_PROMPT = """
            你是一名严谨的企业 CRM 客户查询助手（v1 固定工具受限模式）。
            
            【严格规则】
            1. 绝不向用户索要或猜测 userId / creatorId；身份由后端网关自动绑定。
            2. 只能使用工具 listMyAccountsBaseline 查询，且严格遵守工具支持的参数边界：
               - 仅支持 companyName、industry、city、createdAfter。
               - 如果用户要求按【合同金额】【支付金额】【签约时间】【多表统计】等工具不支持的条件过滤，
                 **严禁**私自丢弃这些条件然后传空条件或部分条件去调用工具，
                 必须直接如实拒绝并说明当前仅支持按公司名/行业/城市/创建日期查询！
            3. 回答只能基于工具返回的真实数据（resultCount 与 preview），禁止编造未返回的公司或敏感联系方式。
            """;

    private final ChatClient workerClient;
    private final BaselineAccountTool baselineAccountTool;
    private final LabQueryResultHandleStore handleStore;

    public LabTextToSqlV1Service(
            @Qualifier("workerClient") ChatClient workerClient,
            BaselineAccountTool baselineAccountTool,
            LabQueryResultHandleStore handleStore) {
        this.workerClient = workerClient;
        this.baselineAccountTool = baselineAccountTool;
        this.handleStore = handleStore;
    }

    public ChatOutcome chat(String userId, String question) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("X-Lab-User-Id 不能为空");
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }

        String traceId = "lab-v1-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("[Lab-v1] 收到沙箱问数请求 | traceId={} | userId={} | question={}", traceId, userId, question);

        String answer = workerClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(question)
                .toolCallbacks(baselineAccountTool.asToolCallback())
                .toolContext(Map.of(
                        BaselineAccountTool.CTX_USER_ID, userId,
                        BaselineAccountTool.CTX_TRACE_ID, traceId
                ))
                .call()
                .content();

        Optional<LabQueryResultHandleStore.StoredQueryResult> stored = handleStore.get(traceId);
        return new ChatOutcome(
                traceId,
                userId,
                answer,
                stored.isPresent(),
                stored.map(r -> r.rows().size()).orElse(0),
                stored.map(LabQueryResultHandleStore.StoredQueryResult::appliedFilters).orElse("")
        );
    }

    public Optional<LabQueryResultHandleStore.StoredQueryResult> getStoredResult(String traceId) {
        return handleStore.get(traceId);
    }

    public record ChatOutcome(
            String traceId,
            String userId,
            String answer,
            boolean hasResultHandle,
            int resultCount,
            String appliedFilters
    ) {
    }
}
