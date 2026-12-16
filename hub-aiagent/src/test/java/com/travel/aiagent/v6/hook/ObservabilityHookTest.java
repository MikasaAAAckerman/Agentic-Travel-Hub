package com.travel.aiagent.v6.hook;

import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.v6.tool.TravelRunScope;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.ErrorEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.hook.PreActingEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.hook.PreReasoningEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.util.context.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("单测：ObservabilityHook 事件链路、指标与任务变更追踪")
class ObservabilityHookTest {

    private static Agent mockAgent() {
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("travel-harness-v6");
        return agent;
    }

    @Test
    @DisplayName("通过 Reactor Context 中的 RuntimeContext 追踪完整生命周期、Token 与任务变更")
    void tracksLifecycleTokensAndTaskMutationViaRuntimeContext() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentMetrics metrics = new AgentMetrics(registry);
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, metrics);

        List<String> progress = new ArrayList<>();
        TravelRunScope scope = new TravelRunScope("u1", "s1", 42L, "tr-42");
        ObservabilityRunState state = new ObservabilityRunState(scope, progress::add);
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .userId("u1")
                .sessionId("s1")
                .put(ObservabilityRunState.class, state)
                .build();
        Context reactorCtx = Context.of("io.agentscope.core.agent.AgentBase.runtimeContext", runtimeContext);

        Agent agent = mockAgent();
        Toolkit toolkit = new Toolkit();
        ToolUseBlock toolUse = new ToolUseBlock("call-1", "replacePendingTasks", Map.of("tasksJson", "[]"));
        Msg reasoningMsg = Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text("calling tool").build())
                .usage(new ChatUsage(120, 45, 0.2))
                .build();

        hook.onEvent(new PreCallEvent(agent, List.of()))
                .contextWrite(reactorCtx).block();
        assertThat(metrics.getActiveAgentCount().get()).isEqualTo(1);

        hook.onEvent(new PreReasoningEvent(agent, "deepseek-chat", GenerateOptions.builder().build(), List.of()))
                .contextWrite(reactorCtx).block();
        hook.onEvent(new PostReasoningEvent(agent, "deepseek-chat", GenerateOptions.builder().build(), reasoningMsg))
                .contextWrite(reactorCtx).block();

        hook.onEvent(new PreActingEvent(agent, toolkit, toolUse))
                .contextWrite(reactorCtx).block();
        hook.onEvent(new PostActingEvent(agent, toolkit, toolUse,
                ToolResultBlock.of("call-1", "replacePendingTasks",
                        TextBlock.builder().text("已替换当前窗口的待接受草案，共 3 条。").build())))
                .contextWrite(reactorCtx).block();

        hook.onEvent(new PostCallEvent(agent, reasoningMsg))
                .contextWrite(reactorCtx).block();

        assertThat(state.reasoningRounds()).isEqualTo(1);
        assertThat(state.inputTokens()).isEqualTo(120);
        assertThat(state.outputTokens()).isEqualTo(45);
        assertThat(state.isTasksMutated()).isTrue();
        assertThat(state.executedTools()).containsExactly("replacePendingTasks");
        assertThat(metrics.getActiveAgentCount().get()).isZero();
        assertThat(metrics.getToolCallTotal().count()).isEqualTo(1.0);
        assertThat(progress).hasSize(2);
        V6ProgressEvent startEvt = V6ProgressEvent.parse(progress.get(0));
        V6ProgressEvent doneEvt = V6ProgressEvent.parse(progress.get(1));
        assertThat(startEvt).isNotNull();
        assertThat(startEvt.type()).isEqualTo("tool_start");
        assertThat(startEvt.tool()).isEqualTo("replacePendingTasks");
        assertThat(startEvt.label()).isEqualTo("写入待定行程草案");
        assertThat(doneEvt).isNotNull();
        assertThat(doneEvt.type()).isEqualTo("tool_done");
        assertThat(doneEvt.callId()).isEqualTo("call-1");
        assertThat(doneEvt.success()).isTrue();
    }

    @Test
    @DisplayName("工具失败或需要确认时不标记 tasksMutated，ErrorEvent 归零活跃 Agent 计数")
    void doesNotMarkMutationOnToolErrorOrClarifyAndResetsActiveCountOnError() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentMetrics metrics = new AgentMetrics(registry);
        List<String> progress = new ArrayList<>();
        ObservabilityRunState state = new ObservabilityRunState(
                new TravelRunScope("u1", "s1", 1L, "tr-err"), progress::add);
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, metrics, state, traceId -> false);

        Agent agent = mockAgent();
        Toolkit toolkit = new Toolkit();
        ToolUseBlock updateUse = new ToolUseBlock("c1", "updateTravelTaskStatus", Map.of());
        ToolResultBlock clarifyResult = new ToolResultBlock(
                "c1",
                "updateTravelTaskStatus",
                List.of(TextBlock.builder().text("需要用户确认，匹配到多条：").build()),
                Map.of(),
                ToolResultState.SUCCESS);
        ToolUseBlock errUse = new ToolUseBlock("c2", "replacePendingTasks", Map.of());
        ToolResultBlock errResult = new ToolResultBlock(
                "c2",
                "replacePendingTasks",
                List.of(TextBlock.builder().text("替换失败：缺少 destination").build()),
                Map.of(),
                ToolResultState.ERROR);

        hook.onEvent(new PreCallEvent(agent, List.of())).block();
        hook.onEvent(new PreActingEvent(agent, toolkit, updateUse)).block();
        hook.onEvent(new PostActingEvent(agent, toolkit, updateUse, clarifyResult)).block();
        hook.onEvent(new PreActingEvent(agent, toolkit, errUse)).block();
        hook.onEvent(new PostActingEvent(agent, toolkit, errUse, errResult)).block();
        hook.onEvent(new ErrorEvent(agent, new RuntimeException("boom"))).block();

        assertThat(state.isTasksMutated()).isFalse();
        assertThat(metrics.getActiveAgentCount().get()).isZero();
        assertThat(metrics.getToolErrorTotal().count()).isEqualTo(1.0);
        assertThat(progress).anyMatch(line -> {
            V6ProgressEvent evt = V6ProgressEvent.parse(line);
            return evt != null
                    && "tool_done".equals(evt.type())
                    && "replacePendingTasks".equals(evt.tool())
                    && Boolean.FALSE.equals(evt.success());
        });
    }

    @Test
    @DisplayName("检测到取消信号时在 PostReasoningEvent 触发协作式停止")
    void stopsAgentCooperativelyWhenCancelled() {
        ObservabilityRunState state = new ObservabilityRunState(
                new TravelRunScope("u1", "s1", 1L, "tr-stop"), null);
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, null, state, "tr-stop"::equals);

        PostReasoningEvent event = new PostReasoningEvent(
                mockAgent(),
                "deepseek-chat",
                GenerateOptions.builder().build(),
                Msg.builder().role(MsgRole.ASSISTANT).content(TextBlock.builder().text("hi").build()).build());

        hook.onEvent(event).block();

        assertThat(event.isStopRequested()).isTrue();
    }

    @Test
    @DisplayName("子专家生命周期不会提前关闭主控 rootSpan 或清零活跃 Agent 计数")
    void subagentLifecycleKeepsRootRunActive() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentMetrics metrics = new AgentMetrics(registry);
        List<String> progress = new ArrayList<>();
        ObservabilityRunState state = new ObservabilityRunState(
                new TravelRunScope("u1", "s1", 9L, "tr-sub"), progress::add);
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, metrics, state, traceId -> false);

        Agent root = mockAgent();
        Agent weatherSub = mock(Agent.class);
        when(weatherSub.getName()).thenReturn("WeatherAgent");

        hook.onEvent(new PreCallEvent(root, List.of())).block();
        assertThat(metrics.getActiveAgentCount().get()).isEqualTo(1);

        hook.onEvent(new PreCallEvent(weatherSub, List.of(
                Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("查询大连明天天气").build()).build()))).block();
        Msg childMsg = Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text("sunny").build())
                .usage(new ChatUsage(25, 10, 0.01))
                .build();
        hook.onEvent(new PostReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), childMsg)).block();
        hook.onEvent(new PostCallEvent(weatherSub, childMsg)).block();

        // 子专家结束后，主控仍处于运行中
        assertThat(metrics.getActiveAgentCount().get()).isEqualTo(1);
        assertThat(state.inputTokens()).isEqualTo(25);
        assertThat(state.outputTokens()).isEqualTo(10);

        hook.onEvent(new PostCallEvent(root, childMsg)).block();
        assertThat(metrics.getActiveAgentCount().get()).isZero();
        assertThat(progress).anyMatch(line -> {
            V6ProgressEvent evt = V6ProgressEvent.parse(line);
            return evt != null && "subagent_start".equals(evt.type())
                    && "WeatherAgent".equals(evt.agent())
                    && "查询大连明天天气".equals(evt.task());
        });
        assertThat(progress).anyMatch(line -> {
            V6ProgressEvent evt = V6ProgressEvent.parse(line);
            return evt != null && "subagent_done".equals(evt.type())
                    && "WeatherAgent".equals(evt.agent())
                    && Boolean.TRUE.equals(evt.success());
        });
    }
}
