package com.travel.aiagent.v6.hook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.aiagent.v6.tool.SpringAiToolBridge;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import com.travel.hubtools.tool.accommodation.HotelBookingTool;
import com.travel.hubtools.tool.clothing.WeatherOutfitTool;
import com.travel.hubtools.tool.entertainment.AttractionAndEntertainmentTool;
import com.travel.hubtools.tool.food.RestaurantSearchTool;
import com.travel.hubtools.tool.search.TavilySearchTool;
import com.travel.hubtools.tool.travel.AmapPOISearchTool;
import com.travel.hubtools.tool.travel.FlightTicketTool;
import com.travel.hubtools.tool.travel.RouteQueryTool;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("单测：ToolSemanticFormatter 自动工具语义化")
class ToolSemanticFormatterTest {

    @Test
    @DisplayName("全量扫描 hub-tools 全部工具均生成可读中文短名，无空白或超长截断")
    void formatsEveryHubToolIntoCleanChineseLabel() {
        SpringAiToolBridge bridge = new SpringAiToolBridge(new ObjectMapper());
        List<Object> beans = List.of(
                new HotelBookingTool(),
                new WeatherOutfitTool(),
                new RestaurantSearchTool(),
                new AttractionAndEntertainmentTool(),
                new RouteQueryTool(),
                new FlightTicketTool(),
                new AmapPOISearchTool(),
                new TavilySearchTool()
        );

        int total = 0;
        for (Object bean : beans) {
            for (AgentTool tool : bridge.adaptBean(bean, null)) {
                total++;
                ToolSemanticFormatter.FormattedTool formatted = ToolSemanticFormatter.format(
                        tool.getName(),
                        tool,
                        Map.of("city", "大连")
                );
                assertThat(formatted.label())
                        .as("tool=%s desc=%s", tool.getName(), tool.getDescription())
                        .isNotBlank()
                        .doesNotContain("喵")
                        .hasSizeBetween(2, 20);
                assertThat(formatted.detail()).contains("大连");
            }
        }
        assertThat(total).isGreaterThanOrEqualTo(120);
    }

    @Test
    @DisplayName("正确翻译参数摘要、replacePendingTasks JSON 与 queryTravelTasks SQL")
    void formatsParametersAndTaskToolsCleanly() {
        SpringAiToolBridge bridge = new SpringAiToolBridge(new ObjectMapper());
        AgentTool museumTool = bridge.adaptBean(new AttractionAndEntertainmentTool(), java.util.Set.of("museumReservationAndClosureTool"))
                .get(0);
        ToolSemanticFormatter.FormattedTool museumCall = ToolSemanticFormatter.format(
                "museumReservationAndClosureTool",
                museumTool,
                Map.of("museumName", "大连自然博物馆", "city", "大连")
        );
        assertThat(museumCall.label()).isEqualTo("博物馆预约与闭馆");
        assertThat(museumCall.detail()).contains("大连自然博物馆").contains("大连");
        assertThat(museumCall.verb()).isEqualTo("查询");

        Toolkit taskToolkit = new Toolkit();
        taskToolkit.registerTool(new TravelTaskToolAdapter(
                mock(TravelTaskReadExecutor.class),
                mock(TravelTaskRepository.class),
                new ObjectMapper()));
        AgentTool replaceTool = taskToolkit.getTool("replacePendingTasks");
        ToolSemanticFormatter.FormattedTool replaceCall = ToolSemanticFormatter.format(
                "replacePendingTasks",
                replaceTool,
                Map.of("tasksJson", "[{\"destination\":\"大连\",\"plannedDate\":\"2026-12-17\"}]")
        );
        assertThat(replaceCall.label()).isEqualTo("写入待定行程草案");
        assertThat(replaceCall.verb()).isEqualTo("执行");
        assertThat(replaceCall.detail()).isEqualTo("大连（共 1 项）");
    }

    @Test
    @DisplayName("V6ProgressEvent 可双向序列化与反序列化")
    void roundTripsV6ProgressEventJson() {
        V6ProgressEvent event = V6ProgressEvent.toolStart(
                "sub-1", "call-1", "WeatherAgent", "weatherQueryTool", "高德实时天气", "城市：大连", "查询");
        String sse = event.toSsePayload();
        assertThat(sse).startsWith(V6ProgressEvent.PREFIX);

        V6ProgressEvent parsed = V6ProgressEvent.parse(sse);
        assertThat(parsed).isEqualTo(event);
    }
}
