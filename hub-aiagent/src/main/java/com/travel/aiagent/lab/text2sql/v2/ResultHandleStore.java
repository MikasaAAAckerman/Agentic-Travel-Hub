package com.travel.aiagent.lab.text2sql.v2;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 分布式就绪的 Claim-Check 结果句柄抽象接口。
 *
 * <p>生产集群环境只需提供 {@code RedisResultHandleStore} 实现（配合 {@code StringRedisTemplate} + TTL）
 * 替换当前默认内存实现即可无缝跨节点共享，调用方业务代码零改动。
 *
 * <p>v2 相比 v1 的两个安全与扩展升级：
 * <ol>
 *   <li>同一次 {@code traceId} 下按 {@code List<QueryResultChunk>} 追加，支持多步调用不互相覆盖</li>
 *   <li>查询时必须校验 {@code currentUserId} 与归属 {@code ownerUserId} 一致，堵死 IDOR 越权漏洞</li>
 * </ol>
 */
public interface ResultHandleStore {

    void append(String traceId, String ownerUserId, QueryResultChunk chunk);

    LookupOutcome getAuthorized(String traceId, String currentUserId);

    /**
     * 同轮请求中每次工具查询的独立结果切片（明细查询 / 聚合统计均可）。
     */
    record QueryResultChunk(
            int stepIndex,
            String mode,
            String entity,
            String appliedFilters,
            long totalCount,
            List<String> columns,
            List<Map<String, Object>> rows,
            Instant executedAt
    ) {
    }

    record StoredTraceResult(
            String traceId,
            String ownerUserId,
            List<QueryResultChunk> chunks
    ) {
    }

    enum LookupStatus {
        FOUND,
        NOT_FOUND,
        FORBIDDEN
    }

    record LookupOutcome(
            LookupStatus status,
            StoredTraceResult result
    ) {
        public static LookupOutcome found(StoredTraceResult result) {
            return new LookupOutcome(LookupStatus.FOUND, result);
        }

        public static LookupOutcome notFound() {
            return new LookupOutcome(LookupStatus.NOT_FOUND, null);
        }

        public static LookupOutcome forbidden() {
            return new LookupOutcome(LookupStatus.FORBIDDEN, null);
        }
    }
}
