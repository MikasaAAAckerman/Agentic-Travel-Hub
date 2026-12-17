package com.travel.aiagent.v6.hook;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("单测：V6MdcScope 作用域注入、JSON 安全转义与线程快照恢复")
class V6MdcScopeTest {

    @AfterEach
    void cleanupMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("进入作用域设置全套 MDC 字段，退出后精准恢复外层快照且不泄漏")
    void appliesAndRestoresOuterMdcSnapshotWithoutLeakage() {
        MDC.put("outerKey", "keep-me");
        MDC.put("traceId", "outer-trace");

        try (V6MdcScope ignored = V6MdcScope.open(
                "tr-v6-1", "u-9", "session_001", 88L,
                "WeatherAgent", "WeatherAgent", 2, "TOOL_CALL")) {
            V6MdcScope.setPlannerInput("line1\n\"quoted\"\\path");
            V6MdcScope.setToolNames("weatherQueryTool");

            assertThat(MDC.get("traceId")).isEqualTo("tr-v6-1");
            assertThat(MDC.get("userId")).isEqualTo("u-9");
            assertThat(MDC.get("sessionId")).isEqualTo("session_001");
            assertThat(MDC.get("chatId")).isEqualTo("88");
            assertThat(MDC.get("agentName")).isEqualTo("WeatherAgent");
            assertThat(MDC.get("subAgentName")).isEqualTo("WeatherAgent");
            assertThat(MDC.get("round")).isEqualTo("2");
            assertThat(MDC.get("isRetry")).isEqualTo("false");
            assertThat(MDC.get("eventType")).isEqualTo("TOOL_CALL");
            assertThat(MDC.get("toolNames")).isEqualTo("weatherQueryTool");
            assertThat(MDC.get("plannerInput")).isEqualTo("line1 \\\"quoted\\\"\\\\path");
        }

        assertThat(MDC.get("outerKey")).isEqualTo("keep-me");
        assertThat(MDC.get("traceId")).isEqualTo("outer-trace");
        assertThat(MDC.get("agentName")).isNull();
        assertThat(MDC.get("subAgentName")).isNull();
        assertThat(MDC.get("round")).isNull();
        assertThat(MDC.get("eventType")).isNull();
        assertThat(MDC.get("toolNames")).isNull();
        assertThat(MDC.get("plannerInput")).isNull();
    }
}
