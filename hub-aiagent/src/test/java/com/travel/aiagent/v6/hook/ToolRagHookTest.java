package com.travel.aiagent.v6.hook;

import com.travel.aiagent.common.core.rag.ToolRagChannel;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.message.ToolResultBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ToolRagHook} 单元测试：验证动态裁剪、常驻保护、失活过滤及异常/超时 fail-open。
 */
class ToolRagHookTest {

    private static final Set<String> PINNED = Set.of("webSearchTool", "searchTravelKnowledge");

    @Test
    @DisplayName("可裁剪工具数未超过 topK 时跳过检索，保留全部工具")
    void skipsRetrievalWhenEligibleCountWithinTopK() {
        ToolRagChannel channel = mock(ToolRagChannel.class);
        ToolRagHook hook = new ToolRagHook(channel, PINNED, 2, Duration.ofSeconds(1));
        Toolkit toolkit = toolkitOf("webSearchTool", "searchTravelKnowledge", "toolA", "toolB");

        hook.onEvent(preCall(toolkit, "查酒店")).block();

        verifyNoInteractions(channel);
        assertThat(toolkit.getToolNames()).containsExactlyInAnyOrder(
                "webSearchTool", "searchTravelKnowledge", "toolA", "toolB");
    }

    @Test
    @DisplayName("常驻工具不占 topK 名额，忽略越界/失活候选并按工具名去重截断")
    void keepsPinnedDeduplicatesAndIgnoresDisallowedOrInactive() {
        ToolRagChannel channel = mock(ToolRagChannel.class);
        when(channel.retrieveCandidates(any(), any())).thenReturn(List.of(
                new Document("other", "x", Map.of("toolBeanName", "deleteTravelTask")),
                new Document("inactive", "x", Map.of("toolBeanName", "toolA", "isActive", "false")),
                new Document("pin", "x", Map.of("toolBeanName", "webSearchTool")),
                new Document("b1", "x", Map.of("toolBeanName", "toolB")),
                new Document("b2", "x", Map.of("toolBeanName", "toolB")),
                new Document("c1", "x", Map.of("toolBeanName", "toolC")),
                new Document("d1", "x", Map.of("toolBeanName", "toolD"))
        ));
        ToolRagHook hook = new ToolRagHook(channel, PINNED, 2, Duration.ofSeconds(1));
        Toolkit toolkit = toolkitOf("webSearchTool", "searchTravelKnowledge", "toolA", "toolB", "toolC", "toolD");

        hook.onEvent(preCall(toolkit, "查餐厅")).block();

        assertThat(toolkit.getToolNames()).containsExactlyInAnyOrder(
                "webSearchTool", "searchTravelKnowledge", "toolB", "toolC");
    }

    @Test
    @DisplayName("检索异常、超时或返回空候选时均 fail-open 保留原工具集")
    void failsOpenOnErrorTimeoutOrEmpty() {
        // 1. 异常
        ToolRagChannel failing = mock(ToolRagChannel.class);
        when(failing.retrieveCandidates(any(), any())).thenThrow(new RuntimeException("pg down"));
        Toolkit t1 = toolkitOf("webSearchTool", "toolA", "toolB", "toolC");
        new ToolRagHook(failing, PINNED, 1, Duration.ofSeconds(1)).onEvent(preCall(t1, "q")).block();
        assertThat(t1.getToolNames()).containsExactlyInAnyOrder("webSearchTool", "toolA", "toolB", "toolC");

        // 2. 空候选
        ToolRagChannel empty = mock(ToolRagChannel.class);
        when(empty.retrieveCandidates(any(), any())).thenReturn(List.of());
        Toolkit t2 = toolkitOf("webSearchTool", "toolA", "toolB", "toolC");
        new ToolRagHook(empty, PINNED, 1, Duration.ofSeconds(1)).onEvent(preCall(t2, "q")).block();
        assertThat(t2.getToolNames()).containsExactlyInAnyOrder("webSearchTool", "toolA", "toolB", "toolC");

        // 3. 超时
        ToolRagChannel slow = mock(ToolRagChannel.class);
        when(slow.retrieveCandidates(any(), any())).thenAnswer(inv -> {
            Thread.sleep(300);
            return List.of(new Document("a", "x", Map.of("toolBeanName", "toolA")));
        });
        Toolkit t3 = toolkitOf("webSearchTool", "toolA", "toolB", "toolC");
        new ToolRagHook(slow, PINNED, 1, Duration.ofMillis(60)).onEvent(preCall(t3, "q")).block();
        assertThat(t3.getToolNames()).containsExactlyInAnyOrder("webSearchTool", "toolA", "toolB", "toolC");
    }

    private static PreCallEvent preCall(Toolkit toolkit, String task) {
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("HotelAgent");
        when(agent.getToolkit()).thenReturn(toolkit);
        return new PreCallEvent(agent, List.of(new UserMessage(task)));
    }

    private static Toolkit toolkitOf(String... names) {
        Toolkit toolkit = new Toolkit();
        for (String name : names) {
            toolkit.registerAgentTool(new AgentTool() {
                @Override
                public String getName() {
                    return name;
                }

                @Override
                public String getDescription() {
                    return name;
                }

                @Override
                public Map<String, Object> getParameters() {
                    return Map.of("type", "object", "properties", Map.of());
                }

                @Override
                public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                    return Mono.just(ToolResultBlock.text("ok"));
                }
            });
        }
        return toolkit;
    }
}
