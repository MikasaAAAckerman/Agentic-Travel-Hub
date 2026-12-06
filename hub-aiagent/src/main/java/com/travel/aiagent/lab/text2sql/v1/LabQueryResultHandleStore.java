package com.travel.aiagent.lab.text2sql.v1;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Claim-Check / 数据句柄存储（取代让大模型手动抄写透传 {@code tempUUID} 的做法）。
 *
 * <p>Java 后端在调用工具时通过 Spring AI {@code ToolContext} 传入 {@code traceId}；
 * 工具将完整（已脱敏）明细写入本存储后，仅向模型返回条数与摘要，调用方/前端凭 {@code traceId}
 * 从 {@code /api/lab/text2sql/v1/results/{traceId}} 拉取完整表格。
 */
@Component
public class LabQueryResultHandleStore {

    private static final int MAX_ENTRIES = 200;

    private final Map<String, StoredQueryResult> store = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, StoredQueryResult> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    public void save(String traceId, String userId, String appliedFilters, List<AccountSummaryVO> rows) {
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        store.put(traceId, new StoredQueryResult(traceId, userId, appliedFilters, List.copyOf(rows), Instant.now()));
    }

    public Optional<StoredQueryResult> get(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(traceId));
    }

    public record StoredQueryResult(
            String traceId,
            String userId,
            String appliedFilters,
            List<AccountSummaryVO> rows,
            Instant savedAt
    ) {
    }
}
