package com.travel.aiagent.v6.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.core.rag.PdfRagChannel;
import com.travel.aiagent.v6.hook.ObservabilityRunState;
import com.travel.aiagent.v6.grounding.EvidenceRegistry;
import com.travel.aiagent.v6.grounding.ConstraintStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("单测：SpringAiToolBridge 与 TravelRagTool 适配")
class SpringAiToolBridgeTest {

    static class SampleSpringAiToolBean {
        int invoked;

        @Tool(description = "测试酒店参数")
        public String hotelAvailabilityQueryTool(String checkInDate, String checkOutDate, int guestCount) {
            invoked++;
            return "ok";
        }

        @Tool(name = "sampleSearchTool", description = "测试带多种参数类型的 Spring AI 工具")
        public String sampleSearchTool(
                @ToolParam(description = "城市名") String city,
                @ToolParam(description = "天数") int days,
                @ToolParam(description = "最低评分", required = false) Double minScore,
                @ToolParam(description = "标签列表", required = false) List<String> tags) {
            return city + "|" + days + "|" + minScore + "|" + tags;
        }

        @Tool(name = "ignoredOtherTool", description = "被白名单过滤的工具")
        public String ignoredOtherTool() {
            return "ignored";
        }

        @Tool(name = "mdcCaptureTool", description = "读取执行线程上的 MDC")
        public String mdcCaptureTool(@ToolParam(description = "城市") String city) {
            return city + "|" + MDC.get("traceId") + "|" + MDC.get("agentName")
                    + "|" + MDC.get("subAgentName") + "|" + MDC.get("eventType")
                    + "|" + MDC.get("toolNames");
        }
    }

    @Test
    void rejectsBeforeInvocationAndEvidenceRegistration() {
        Toolkit toolkit = new Toolkit();
        var bean = new SampleSpringAiToolBean();
        new SpringAiToolBridge(new ObjectMapper()).registerBean(toolkit, bean);
        var registry = new EvidenceRegistry();
        var context = RuntimeContext.builder().put(EvidenceRegistry.class, registry)
                .put(ConstraintStore.class, ConstraintStore.fromInput("旅行日期：4月1日至4月5日")).build();
        var hotel = toolkit.getTool("hotelAvailabilityQueryTool");
        for (String end : List.of("2027-04-06", "2027-04-01", "2027-02-29")) {
            var result = hotel.callAsync(ToolCallParam.builder().runtimeContext(context).input(Map.of(
                    "checkInDate", "2027-04-01", "checkOutDate", end, "guestCount", 2)).build()).block();
            assertThat(result.getState()).isEqualTo(ToolResultState.ERROR);
        }
        assertThat(bean.invoked).isZero();
        assertThat(registry.find("F1")).isNull();
        var result = hotel.callAsync(ToolCallParam.builder().runtimeContext(context).input(Map.of(
                "checkInDate", "2027-04-01", "checkOutDate", "2027-04-05", "guestCount", 2)).build()).block();
        assertThat(textOf(result)).isEqualTo("[F1] ok");
        assertThat(bean.invoked).isOne();
    }

    @Test
    @DisplayName("真实桥接调用签发请求内证据，另一请求不可见")
    void registersToolEvidence() {
        Toolkit toolkit = new Toolkit();
        new SpringAiToolBridge(new ObjectMapper()).registerBean(toolkit, new SampleSpringAiToolBean());
        var registry = new EvidenceRegistry();
        var context = RuntimeContext.builder().put(EvidenceRegistry.class, registry).build();
        var result = toolkit.getTool("ignoredOtherTool").callAsync(ToolCallParam.builder()
                .runtimeContext(context).input(Map.of()).build()).block();
        assertThat(textOf(result)).isEqualTo("[F1] ignored");
        assertThat(registry.find("F1").tool()).isEqualTo("ignoredOtherTool");
        assertThat(registry.find("F1").payload()).isEqualTo("ignored");
        assertThat(registry.audit("专家", "引用 [F1]，未知 [F999]"))
                .isEqualTo(new EvidenceRegistry.Audit(2, 1));
        assertThat(new EvidenceRegistry().audit("主控", "上轮 [F1]"))
                .isEqualTo(new EvidenceRegistry.Audit(1, 1));
    }

    @Test
    @DisplayName("SpringAiToolBridge 解析 Spring AI @Tool 参数、过滤白名单并正确转换执行")
    void bridgesSpringAiToolMethodsWithWhitelistAndTypeConversion() {
        SpringAiToolBridge bridge = new SpringAiToolBridge(new ObjectMapper());
        Toolkit toolkit = new Toolkit();
        bridge.registerBean(toolkit, new SampleSpringAiToolBean(), Set.of("sampleSearchTool"));

        assertThat(toolkit.getToolNames()).containsExactly("sampleSearchTool");
        AgentTool tool = toolkit.getTool("sampleSearchTool");
        assertThat(tool.getDescription()).contains("Spring AI 工具");

        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) tool.getParameters().get("properties");
        assertThat(props).containsKeys("city", "days", "minScore", "tags");

        ToolResultBlock result = tool.callAsync(ToolCallParam.builder()
                .input(Map.of(
                        "city", "京都",
                        "days", "3",
                        "minScore", 4.5,
                        "tags", List.of("赏樱", "抹茶")))
                .build()).block();

        assertThat(result).isNotNull();
        assertThat(result.getState()).isNotEqualTo(ToolResultState.ERROR);
        assertThat(textOf(result)).isEqualTo("京都|3|4.5|[赏樱, 抹茶]");
    }

    @Test
    @DisplayName("TravelRagTool 正常返回页码溯源片段，底层异常或未启用时 fail-open 降级提示")
    void travelRagToolReturnsFormattedDocsAndFailsOpen() {
        PdfRagChannel channel = mock(PdfRagChannel.class);
        when(channel.retrieve("京都交通", 5)).thenReturn(List.of(
                Document.builder()
                        .text("建议使用 ICOCA 卡乘坐京都市营地铁。")
                        .metadata(Map.of("docName", "日本攻略.pdf", "page", 12))
                        .build()));

        TravelRagTool ragTool = new TravelRagTool(channel);
        String hit = ragTool.searchTravelKnowledge("京都交通");
        assertThat(hit).contains("[日本攻略.pdf p.12]").contains("ICOCA");

        when(channel.retrieve("异常查询", 5)).thenThrow(new RuntimeException("ES offline"));
        String degraded = ragTool.searchTravelKnowledge("异常查询");
        assertThat(degraded).contains("暂不可用").contains("联网搜索");

        TravelRagTool disabledRag = new TravelRagTool((PdfRagChannel) null);
        assertThat(disabledRag.searchTravelKnowledge("任意")).contains("未启用");
    }

    @Test
    @DisplayName("原生知识库工具异常降级时保留专家链路并恢复外层 MDC")
    void nativeRagRestoresMdcOnFailure() {
        PdfRagChannel channel = mock(PdfRagChannel.class);
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("EntertainmentAgent");
        TravelRunScope scope = new TravelRunScope("u-rag", "s-rag", 7L, "tr-rag");
        RuntimeContext context = RuntimeContext.builder().put(TravelRunScope.class, scope).build();
        when(channel.retrieve("京都交通", 5)).thenAnswer(invocation -> {
            assertThat(MDC.get("traceId")).isEqualTo("tr-rag");
            assertThat(MDC.get("subAgentName")).isEqualTo("EntertainmentAgent");
            assertThat(MDC.get("toolNames")).isEqualTo("searchTravelKnowledge");
            throw new IllegalStateException("检索失败");
        });
        Map<String, String> previous = MDC.getCopyOfContextMap();
        try {
            MDC.put("traceId", "outer");
            String result = new TravelRagTool(channel).searchTravelKnowledge("京都交通", context, agent);
            assertThat(result).contains("暂不可用");
            assertThat(MDC.get("traceId")).isEqualTo("outer");
        } finally {
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    @Test
    @DisplayName("SpringAiToolBridge 在 boundedElastic 工具线程自动桥接并在完成后清理 MDC")
    void bridgesAndRestoresMdcAcrossToolExecutionThread() {
        SpringAiToolBridge bridge = new SpringAiToolBridge(new ObjectMapper());
        Toolkit toolkit = new Toolkit();
        bridge.registerBean(toolkit, new SampleSpringAiToolBean(), Set.of("mdcCaptureTool"));

        TravelRunScope scope = new TravelRunScope("u-tool", "s-tool", 7L, "tr-tool-7");
        ObservabilityRunState state = new ObservabilityRunState(scope, s -> {});
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .userId("u-tool")
                .sessionId("s-tool")
                .put(TravelRunScope.class, scope)
                .put(ObservabilityRunState.class, state)
                .build();
        Agent subAgent = mock(Agent.class);
        when(subAgent.getName()).thenReturn("WeatherAgent");

        AgentTool tool = toolkit.getTool("mdcCaptureTool");
        ToolResultBlock result = tool.callAsync(ToolCallParam.builder()
                .agent(subAgent)
                .runtimeContext(runtimeContext)
                .input(Map.of("city", "杭州"))
                .build()).block();

        assertThat(textOf(result)).isEqualTo("杭州|tr-tool-7|WeatherAgent|WeatherAgent|TOOL_CALL|mdcCaptureTool");
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    private static String textOf(ToolResultBlock block) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock content : block.getOutput()) {
            if (content instanceof TextBlock tb) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }
}
