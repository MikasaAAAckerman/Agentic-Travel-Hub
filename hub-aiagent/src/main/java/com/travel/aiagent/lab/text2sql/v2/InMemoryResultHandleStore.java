package com.travel.aiagent.lab.text2sql.v2;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ResultHandleStore} 的单机内存 LRU 默认实现（零外部 Redis 依赖，便于实验分支与 CI 单测直接运行）。
 *
 * <p>生产集群替换思路：新增 {@code RedisResultHandleStore} 实现 {@link ResultHandleStore}，
 * 内部以 {@code lab:v2:result:{traceId}} 为 Key 序列化 {@link StoredTraceResult} 并设置 30 分钟 TTL。
 */
@Component
public class InMemoryResultHandleStore implements ResultHandleStore {

    private static final int MAX_ENTRIES = 200;

    private final Map<String, TraceBucket> store = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TraceBucket> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    @Override
    public void append(String traceId, String ownerUserId, QueryResultChunk chunk) {
        if (traceId == null || traceId.isBlank() || ownerUserId == null || ownerUserId.isBlank() || chunk == null) {
            return;
        }
        synchronized (store) {
            TraceBucket bucket = store.get(traceId);
            if (bucket == null) {
                bucket = new TraceBucket(ownerUserId, new ArrayList<>());
                store.put(traceId, bucket);
            } else if (!bucket.ownerUserId.equals(ownerUserId)) {
                throw new IllegalStateException("同一 traceId 下检测到归属人冲突，拒绝追加");
            }
            int nextStep = bucket.chunks.size() + 1;
            QueryResultChunk numbered = new QueryResultChunk(
                    nextStep,
                    chunk.mode(),
                    chunk.entity(),
                    chunk.appliedFilters(),
                    chunk.totalCount(),
                    List.copyOf(chunk.columns()),
                    List.copyOf(chunk.rows()),
                    chunk.executedAt()
            );
            bucket.chunks.add(numbered);
        }
    }

    @Override
    public LookupOutcome getAuthorized(String traceId, String currentUserId) {
        if (traceId == null || traceId.isBlank()) {
            return LookupOutcome.notFound();
        }
        TraceBucket bucket;
        List<QueryResultChunk> snapshot;
        synchronized (store) {
            bucket = store.get(traceId);
            if (bucket == null) {
                return LookupOutcome.notFound();
            }
            if (currentUserId == null || !bucket.ownerUserId.equals(currentUserId)) {
                return LookupOutcome.forbidden();
            }
            snapshot = List.copyOf(bucket.chunks);
        }
        return LookupOutcome.found(new StoredTraceResult(traceId, bucket.ownerUserId, snapshot));
    }

    private record TraceBucket(String ownerUserId, List<QueryResultChunk> chunks) {
    }
}
