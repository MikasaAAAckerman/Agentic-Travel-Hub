package com.travel.aiagent.v6.grounding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.v6.tool.TravelRunScope;
import io.agentscope.core.agent.RuntimeContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.helpers.MessageFormatter;

/** 日志只记录可观察到的输入、比较和判定。明细单独开关，避免原话随普通 DEBUG 一起落盘。 */
public record GovernanceLog(String traceId) {
    private static final Logger LOG = LoggerFactory.getLogger(GovernanceLog.class);
    private static final Logger DETAIL = LoggerFactory.getLogger("v6.grounding.detail");
    private static final ObjectMapper JSON = new ObjectMapper();

    public static GovernanceLog from(RuntimeContext context) {
        var scope = context == null ? null : context.get(TravelRunScope.class);
        return new GovernanceLog(scope == null ? MDC.get("traceId") : scope.traceId());
    }

    public void info(String message, Object... args) {
        String text = MessageFormatter.arrayFormat(message, args).getMessage();
        write(false, text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').replace('"', '”').replace('\\', '/'));
    }

    public void detail(String stage, Object fields) {
        if (!DETAIL.isDebugEnabled()) return;
        try {
            String json = JSON.writeValueAsString(fields);
            write(true, stage + " | " + (json.length() <= 4096 ? json : "明细超限，省略 | chars=" + json.length()));
        } catch (Exception ignored) {
            info("{} | 明细序列化失败，跳过日志", stage);
        }
    }

    // 模型回调可能已经换线程。只在实际输出的瞬间绑定追踪号，不污染下一次调用。
    private void write(boolean detail, String message) {
        String previous = MDC.get("traceId");
        try {
            if (traceId != null) MDC.put("traceId", traceId);
            if (detail) DETAIL.debug("[V6-Guard] {}", message);
            else LOG.info("[V6-Guard] {}", message);
        } finally {
            if (previous == null) MDC.remove("traceId");
            else MDC.put("traceId", previous);
        }
    }
}
