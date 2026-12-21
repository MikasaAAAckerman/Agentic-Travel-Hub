package com.travel.aiagent.v6.grounding;

import io.agentscope.core.agent.RuntimeContext;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** 每次执行独有，专家并行登记。编号只指向一次工具返回，不为其中的自然语言断言背书。 */
@Slf4j
public final class EvidenceRegistry {
    public enum Kind { TOOL_OUTPUT, TASK_QUERY, WRITE_RECEIPT }
    public record Evidence(String tool, Kind kind, Instant observedAt, Object payload, String text) {}
    static final Pattern REF = Pattern.compile("\\[(F[0-9]+)]");

    public static String stripHistoryRefs(String text) {
        return text == null ? "" : REF.matcher(text).replaceAll("");
    }
    private final AtomicInteger sequence = new AtomicInteger();
    private final Map<String, Evidence> entries = new ConcurrentHashMap<>();

    public static String attach(RuntimeContext context, String tool, Kind kind, Object payload, String text) {
        EvidenceRegistry registry = context == null ? null : context.get(EvidenceRegistry.class);
        if (registry == null || payload == null || text == null || text.isBlank()) return text;
        String id = "F" + registry.sequence.incrementAndGet();
        registry.entries.put(id, new Evidence(tool, kind, Instant.now(), payload, text));
        GovernanceLog.from(context).info("登记工具证据 | id={} | tool={} | kind={} | 字符数={}", id, tool, kind, text.length());
        return "[" + id + "] " + text;
    }

    public Evidence find(String id) { return entries.get(id); }

    /** 影子检查只统计引用是否存在，不重试、不改变正文，也不打印工具内容。 */
    public record Audit(int cited, int unknown) {}

    public Audit audit(String agent, String text) {
        var refs = REF.matcher(text == null ? "" : text);
        int cited = 0, unknown = 0;
        while (refs.find()) {
            cited++;
            if (!entries.containsKey(refs.group(1))) unknown++;
        }
        log.info("[V6-Evidence] 引用编号影子检查（仅验证编号存在） | agent={} | registered={} | cited={} | unknown={}",
                agent, entries.size(), cited, unknown);
        return new Audit(cited, unknown);
    }
}
