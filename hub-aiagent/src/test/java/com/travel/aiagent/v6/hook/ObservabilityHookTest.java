package com.travel.aiagent.v6.hook;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.metrics.LlmCallMetrics;
import com.travel.aiagent.common.repository.LlmCallLogRepository;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.v6.tool.TravelRunScope;
import com.travel.common.domain.LlmCallLog;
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
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import reactor.util.context.Context;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("单测：ObservabilityHook 事件链路、指标与任务变更追踪")
class ObservabilityHookTest {

    private static Agent mockAgent() {
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("travel-harness-v6");
        return agent;
    }

    @Test
    @DisplayName("通过 RuntimeContext 追踪生命周期和 Token，不根据成功文案猜测行程是否变更")
    void tracksLifecycleWithoutInferringMutationFromText() {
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
        assertThat(state.isTasksMutated()).isFalse();
        assertThat(metrics.getPlannerDuration().count()).isEqualTo(1);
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
        assertThat(metrics.getPlannerDuration().count()).isZero();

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

    @Test
    @DisplayName("并行专家复用调用 ID 时，异常和正常收尾均只关闭自己的残留工具一次")
    void closesOnlyOwnDanglingTools() {
        ObservabilityRunState state = new ObservabilityRunState(
                new TravelRunScope("u", "s", 1L, "trace"), null);
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, null, state, id -> false);
        Agent first = mock(Agent.class);
        Agent second = mock(Agent.class);
        when(first.getName()).thenReturn("WeatherAgent");
        when(second.getName()).thenReturn("WeatherAgent");
        Span a = mock(Span.class);
        Span b = mock(Span.class);
        hook.onEvent(new PreCallEvent(first, List.of())).block();
        hook.onEvent(new PreCallEvent(second, List.of())).block();
        state.putToolCall("same", a, 1, state.resolveSubagentRunId(
                ObservabilityRunState.agentInstanceKey(first, first.getName())), false, null);
        state.putToolCall("same", b, 1, state.resolveSubagentRunId(
                ObservabilityRunState.agentInstanceKey(second, second.getName())), false, null);
        hook.onEvent(new ErrorEvent(first, new RuntimeException("中断"))).block();
        verify(a).tag("success", "false");
        verify(a).end();
        verify(b, times(0)).end();
        hook.onEvent(new PostCallEvent(second, Msg.builder().role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text("完成").build()).build())).block();
        verify(b).end();
        state.closeDanglingToolSpans();
        verify(a).end();
        verify(b).end();
    }

    @Test
    @DisplayName("Span 按 Root -> agent_spawn -> Subagent -> Reasoning / Tool 严格四层父子挂载且并发隔离")
    void buildsFourLevelSpanHierarchyAcrossConcurrentSubagents() {
        List<RecordedSpan> recorded = new ArrayList<>();
        Tracer recordingTracer = mock(Tracer.class);
        when(recordingTracer.nextSpan()).thenAnswer(inv -> createRecordingSpan(null, recorded));
        when(recordingTracer.nextSpan(any(Span.class)))
                .thenAnswer(inv -> createRecordingSpan(inv.getArgument(0), recorded));

        ObservabilityRunState state = new ObservabilityRunState(
                new TravelRunScope("u1", "s1", 10L, "tr-tree"), line -> {});
        ObservabilityHook hook = new ObservabilityHook(recordingTracer, null, state, traceId -> false);

        Agent root = mockAgent();
        Agent weatherSub = mock(Agent.class);
        when(weatherSub.getName()).thenReturn("WeatherAgent");
        Agent foodSub = mock(Agent.class);
        when(foodSub.getName()).thenReturn("FoodAgent");

        Toolkit toolkit = new Toolkit();
        ToolUseBlock spawnWeather = new ToolUseBlock(
                "sp-w", "agent_spawn", Map.of("agent_id", "WeatherAgent", "task", "查天气"));
        ToolUseBlock spawnFood = new ToolUseBlock(
                "sp-f", "agent_spawn", Map.of("agent_id", "FoodAgent", "task", "找美食"));
        ToolUseBlock weatherTool = new ToolUseBlock("tw-1", "weatherQueryTool", Map.of("city", "广州"));
        ToolUseBlock foodTool = new ToolUseBlock("tf-1", "authenticLocalFoodTool", Map.of("city", "广州"));
        Msg msg = Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text("ok").build())
                .usage(new ChatUsage(15, 5, 0.01))
                .build();

        // 1. Root 发起两路并行 agent_spawn
        hook.onEvent(new PreCallEvent(root, List.of())).block();
        hook.onEvent(new PreReasoningEvent(root, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
        hook.onEvent(new PostReasoningEvent(root, "deepseek-chat", GenerateOptions.builder().build(), msg)).block();
        hook.onEvent(new PreActingEvent(root, toolkit, spawnWeather)).block();
        hook.onEvent(new PreActingEvent(root, toolkit, spawnFood)).block();

        // 2. 两个 Subagent 并发执行（交错触发 PreCall / PreReasoning / PreActing）
        hook.onEvent(new PreCallEvent(weatherSub, List.of())).block();
        hook.onEvent(new PreCallEvent(foodSub, List.of())).block();
        hook.onEvent(new PreReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
        hook.onEvent(new PreReasoningEvent(foodSub, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
        hook.onEvent(new PostReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), msg)).block();
        hook.onEvent(new PostReasoningEvent(foodSub, "deepseek-chat", GenerateOptions.builder().build(), msg)).block();

        hook.onEvent(new PreActingEvent(weatherSub, toolkit, weatherTool)).block();
        hook.onEvent(new PreActingEvent(foodSub, toolkit, foodTool)).block();
        hook.onEvent(new PostActingEvent(weatherSub, toolkit, weatherTool,
                ToolResultBlock.of("tw-1", "weatherQueryTool", TextBlock.builder().text("sunny").build()))).block();
        hook.onEvent(new PostActingEvent(foodSub, toolkit, foodTool,
                ToolResultBlock.of("tf-1", "authenticLocalFoodTool", TextBlock.builder().text("dimsum").build()))).block();

        hook.onEvent(new PreReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
        hook.onEvent(new PostReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), msg)).block();
        hook.onEvent(new PostCallEvent(weatherSub, msg)).block();
        hook.onEvent(new PostCallEvent(foodSub, msg)).block();

        hook.onEvent(new PostActingEvent(root, toolkit, spawnWeather,
                ToolResultBlock.of("sp-w", "agent_spawn", TextBlock.builder().text("done").build()))).block();
        hook.onEvent(new PostActingEvent(root, toolkit, spawnFood,
                ToolResultBlock.of("sp-f", "agent_spawn", TextBlock.builder().text("done").build()))).block();
        hook.onEvent(new PostCallEvent(root, msg)).block();

        RecordedSpan rootSpan = findSpan(recorded, "Agent.travel-harness-v6");
        RecordedSpan spawnWeatherSpan = findSpan(recorded, "Tool.agent_spawn:WeatherAgent");
        RecordedSpan spawnFoodSpan = findSpan(recorded, "Tool.agent_spawn:FoodAgent");
        RecordedSpan weatherSubSpan = findSpan(recorded, "Subagent.WeatherAgent");
        RecordedSpan foodSubSpan = findSpan(recorded, "Subagent.FoodAgent");
        RecordedSpan weatherReason1 = findSpan(recorded, "Reasoning.WeatherAgent#1");
        RecordedSpan weatherReason2 = findSpan(recorded, "Reasoning.WeatherAgent#2");
        RecordedSpan foodReason1 = findSpan(recorded, "Reasoning.FoodAgent#1");
        RecordedSpan weatherToolSpan = findSpan(recorded, "Tool.weatherQueryTool");
        RecordedSpan foodToolSpan = findSpan(recorded, "Tool.authenticLocalFoodTool");

        assertThat(rootSpan.parent).isNull();
        assertThat(spawnWeatherSpan.parent).isSameAs(rootSpan.proxy);
        assertThat(spawnFoodSpan.parent).isSameAs(rootSpan.proxy);
        assertThat(weatherSubSpan.parent).isSameAs(spawnWeatherSpan.proxy);
        assertThat(foodSubSpan.parent).isSameAs(spawnFoodSpan.proxy);
        assertThat(weatherReason1.parent).isSameAs(weatherSubSpan.proxy);
        assertThat(weatherReason2.parent).isSameAs(weatherSubSpan.proxy);
        assertThat(foodReason1.parent).isSameAs(foodSubSpan.proxy);
        assertThat(weatherToolSpan.parent).isSameAs(weatherSubSpan.proxy);
        assertThat(foodToolSpan.parent).isSameAs(foodSubSpan.proxy);
        assertThat(weatherSubSpan.tags).containsEntry("reasoning.rounds", "2");
        assertThat(foodSubSpan.tags).containsEntry("reasoning.rounds", "1");
        assertThat(recorded).allMatch(s -> s.ended);
    }

    @Test
    @DisplayName("Hook 生命周期日志准确携带 ELK MDC 字段并在回调结束后无残留")
    void populatesScopedMdcOnHookLogsWithoutLeakingThreadState() {
        Logger hookLogger = (Logger) LoggerFactory.getLogger(ObservabilityHook.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        hookLogger.addAppender(appender);
        MDC.clear();

        try {
            TravelRunScope scope = new TravelRunScope("u-mdc", "s-mdc", 99L, "tr-mdc-99");
            ObservabilityRunState state = new ObservabilityRunState(scope, s -> {});
            ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, null, state, null);

            Agent root = mockAgent();
            Agent weatherSub = mock(Agent.class);
            when(weatherSub.getName()).thenReturn("WeatherAgent");
            Toolkit toolkit = new Toolkit();

            ToolUseBlock weatherUse = new ToolUseBlock("tw-1", "weatherQueryTool", Map.of("city", "广州"));
            Msg subReasoningMsg = Msg.builder()
                    .role(MsgRole.ASSISTANT)
                    .content(List.of(TextBlock.builder().text("查询广州天气").build(), weatherUse))
                    .usage(new ChatUsage(50, 20, 0.1))
                    .build();
            Msg finalMsg = Msg.builder()
                    .role(MsgRole.ASSISTANT)
                    .content(TextBlock.builder().text("广州明日小雨").build())
                    .build();

            hook.onEvent(new PreCallEvent(root, List.of())).block();
            hook.onEvent(new PreCallEvent(weatherSub, List.of())).block();
            hook.onEvent(new PreReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
            hook.onEvent(new PostReasoningEvent(weatherSub, "deepseek-chat", GenerateOptions.builder().build(), subReasoningMsg)).block();
            hook.onEvent(new PreActingEvent(weatherSub, toolkit, weatherUse)).block();
            hook.onEvent(new PostActingEvent(weatherSub, toolkit, weatherUse,
                    ToolResultBlock.of("tw-1", "weatherQueryTool", TextBlock.builder().text("18°C 小雨").build()))).block();
            hook.onEvent(new PostCallEvent(weatherSub, finalMsg)).block();
            hook.onEvent(new PostCallEvent(root, finalMsg)).block();

            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

            List<ILoggingEvent> logs = appender.list;
            ILoggingEvent subPostReasoning = logs.stream()
                    .filter(e -> e.getFormattedMessage().contains("PostReasoning")
                            && "WeatherAgent".equals(e.getMDCPropertyMap().get("subAgentName")))
                    .findFirst()
                    .orElseThrow();
            assertThat(subPostReasoning.getMDCPropertyMap())
                    .containsEntry("traceId", "tr-mdc-99")
                    .containsEntry("agentName", "WeatherAgent")
                    .containsEntry("subAgentName", "WeatherAgent")
                    .containsEntry("round", "1")
                    .containsEntry("eventType", "PLANNER_OUTPUT")
                    .containsEntry("plannerAction", "TOOL_CALL")
                    .containsEntry("toolNames", "weatherQueryTool")
                    .containsEntry("plannerOutput", "查询广州天气");

            ILoggingEvent subPostActing = logs.stream()
                    .filter(e -> e.getFormattedMessage().contains("PostActing"))
                    .findFirst()
                    .orElseThrow();
            assertThat(subPostActing.getMDCPropertyMap())
                    .containsEntry("eventType", "TOOL_FINISH")
                    .containsEntry("toolNames", "weatherQueryTool")
                    .containsEntry("workerConclusion", "18°C 小雨");

            ILoggingEvent rootPostCall = logs.stream()
                    .filter(e -> e.getFormattedMessage().contains("[V6-Hook] PostCall"))
                    .findFirst()
                    .orElseThrow();
            assertThat(rootPostCall.getMDCPropertyMap())
                    .containsEntry("traceId", "tr-mdc-99")
                    .containsEntry("agentName", "travel-harness-v6")
                    .containsEntry("eventType", "ORCHESTRATOR_FINISH")
                    .doesNotContainKey("subAgentName");
        } finally {
            hookLogger.detachAppender(appender);
            MDC.clear();
        }
    }

    @Test
    @DisplayName("v6 推理成功与异常时自动通过 LlmCallLogService 落库分步明细与指标（含 fail-open）")
    void persistsStepByStepLlmCallLogsAndMetricsWithFailOpen() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmCallMetrics llmMetrics = new LlmCallMetrics(registry);
        LlmCallLogRepository repository = mock(LlmCallLogRepository.class);
        LlmCallLogService llmCallLogService = new LlmCallLogService(repository, llmMetrics);

        TravelRunScope scope = new TravelRunScope("u-log", "s-log", 123L, "tr-log-123");
        ObservabilityRunState state = new ObservabilityRunState(scope, s -> {});
        ObservabilityHook hook = new ObservabilityHook(Tracer.NOOP, null, state, null, llmCallLogService);

        Agent root = mockAgent();
        Agent weatherSub = mock(Agent.class);
        when(weatherSub.getName()).thenReturn("WeatherAgent");

        // 1. 主控第一轮：发起 agent_spawn 派发任务
        Msg rootSysMsg = Msg.builder().role(MsgRole.SYSTEM)
                .content(TextBlock.builder().text("你是总控专家").build()).build();
        Msg rootUserMsg = Msg.builder().role(MsgRole.USER)
                .content(TextBlock.builder().text("查广州明天天气").build()).build();
        PreReasoningEvent rootPre = new PreReasoningEvent(
                root, "deepseek-chat", GenerateOptions.builder().build(), List.of(rootUserMsg));
        rootPre.setSystemMessage(rootSysMsg);

        ToolUseBlock spawnWeather = new ToolUseBlock(
                "sp-1", "agent_spawn", Map.of("agent_id", "WeatherAgent", "task", "查天气"));
        Msg rootOut = Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(List.of(spawnWeather))
                .usage(new ChatUsage(100, 30, 0.1))
                .build();

        hook.onEvent(new PreCallEvent(root, List.of(rootUserMsg))).block();
        hook.onEvent(rootPre).block();
        hook.onEvent(new PostReasoningEvent(root, "deepseek-chat", GenerateOptions.builder().build(), rootOut)).block();

        // 2. 子专家带入前置工具返回结果进行第二轮总结，并在第三轮中途触发推理异常
        hook.onEvent(new PreCallEvent(weatherSub, List.of(rootUserMsg))).block();
        Msg subSysMsg = Msg.builder().role(MsgRole.SYSTEM)
                .content(TextBlock.builder().text("你是气象专家").build()).build();
        Msg subTask = Msg.builder().role(MsgRole.USER)
                .content(TextBlock.builder().text("查广州明天天气").build()).build();
        ToolUseBlock weatherCall = new ToolUseBlock("tw-1", "weatherQueryTool", Map.of("city", "广州"));
        Msg subPrevAssistant = Msg.builder().role(MsgRole.ASSISTANT).content(List.of(weatherCall)).build();
        Msg subToolResultMsg = Msg.builder().role(MsgRole.TOOL)
                .content(ToolResultBlock.of("tw-1", "weatherQueryTool",
                        TextBlock.builder().text("阴天 15~20°C").build()))
                .build();
        PreReasoningEvent subPre = new PreReasoningEvent(
                weatherSub,
                "deepseek-reasoner-extremely-long-model-name-over-32-chars",
                GenerateOptions.builder().build(),
                List.of(subTask, subPrevAssistant, subToolResultMsg));
        subPre.setSystemMessage(subSysMsg);

        Msg subAnswer = Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text("明天阴天建议带伞").build())
                .usage(new ChatUsage(200, 40, 0.2))
                .build();

        hook.onEvent(subPre).block();
        hook.onEvent(new PostReasoningEvent(
                weatherSub, "deepseek-reasoner-extremely-long-model-name-over-32-chars",
                GenerateOptions.builder().build(), subAnswer)).block();

        // 3. 第三轮推理中途抛出异常，应补录一条失败明细且不阻塞调用链
        PreReasoningEvent subErrPre = new PreReasoningEvent(
                weatherSub, "deepseek-chat", GenerateOptions.builder().build(), List.of(subTask));
        hook.onEvent(subErrPre).block();
        hook.onEvent(new ErrorEvent(weatherSub, new RuntimeException("模型超时"))).block();

        ArgumentCaptor<LlmCallLog> captor = ArgumentCaptor.forClass(LlmCallLog.class);
        verify(repository, times(3)).insert(captor.capture());

        List<LlmCallLog> rows = captor.getAllValues();
        LlmCallLog rootRow = rows.get(0);
        assertThat(rootRow.getTraceId()).isEqualTo("tr-log-123");
        assertThat(rootRow.getUserId()).isEqualTo("u-log");
        assertThat(rootRow.getSessionId()).isEqualTo("s-log");
        assertThat(rootRow.getChatId()).isEqualTo(123L);
        assertThat(rootRow.getVersion()).isEqualTo("v6");
        assertThat(rootRow.getParsedOutput()).contains("\"runId\":\"root\"");
        assertThat(rootRow.getCallType()).isEqualTo(LlmCallLog.CallType.PLANNER);
        assertThat(rootRow.getAgentName()).isEqualTo("travel-harness-v6");
        assertThat(rootRow.getSystemPrompt()).isEqualTo("你是总控专家");
        assertThat(rootRow.getUserInput()).isEqualTo("查广州明天天气");
        assertThat(rootRow.getToolCalls()).contains("agent_spawn").contains("WeatherAgent");
        assertThat(rootRow.getPromptTokens()).isEqualTo(100);
        assertThat(rootRow.getCompletionTokens()).isEqualTo(30);
        assertThat(rootRow.getSuccess()).isTrue();

        LlmCallLog subRow = rows.get(1);
        assertThat(subRow.getCallType()).isEqualTo(LlmCallLog.CallType.WORKER);
        assertThat(subRow.getAgentName()).isEqualTo("WeatherAgent");
        assertThat(subRow.getParsedOutput()).contains("\"runId\":\"sub-1\"");
        assertThat(subRow.getModelName()).hasSize(32);
        assertThat(subRow.getToolResults()).contains("weatherQueryTool").contains("阴天 15~20°C");
        assertThat(subRow.getHistoryContext()).contains("ASSISTANT");
        assertThat(subRow.getLlmOutput()).isEqualTo("明天阴天建议带伞");
        assertThat(subRow.getSuccess()).isTrue();

        LlmCallLog errRow = rows.get(2);
        assertThat(errRow.getCallType()).isEqualTo(LlmCallLog.CallType.WORKER);
        assertThat(errRow.getSuccess()).isFalse();
        assertThat(errRow.getErrorMessage()).isEqualTo("模型超时");
        assertThat(errRow.getParsedOutput()).contains("\"runId\":\"sub-1\"");

        assertThat(registry.counter("llm_call_total",
                "call_type", "PLANNER", "agent_name", "travel-harness-v6", "model_name", "deepseek-chat").count())
                .isEqualTo(1.0);
        assertThat(registry.counter("llm_call_errors_total",
                "call_type", "WORKER", "agent_name", "WeatherAgent", "model_name", "deepseek-chat").count())
                .isEqualTo(1.0);

        // 验证数据库入库异常时严格 fail-open，不影响 Hook 返回
        doThrow(new RuntimeException("DB down")).when(repository).insert(any());
        PreReasoningEvent failOpenPre = new PreReasoningEvent(
                root, "deepseek-chat", GenerateOptions.builder().build(), List.of(rootUserMsg));
        assertThatCode(() -> {
            hook.onEvent(failOpenPre).block();
            hook.onEvent(new PostReasoningEvent(root, "deepseek-chat", GenerateOptions.builder().build(), rootOut)).block();
        }).doesNotThrowAnyException();
    }

    private static RecordedSpan findSpan(List<RecordedSpan> spans, String name) {
        return spans.stream()
                .filter(s -> name.equals(s.name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing span: " + name));
    }

    private static Span createRecordingSpan(Span parent, List<RecordedSpan> recorded) {
        RecordedSpan state = new RecordedSpan(parent);
        recorded.add(state);
        Span proxy = (Span) Proxy.newProxyInstance(
                ObservabilityHookTest.class.getClassLoader(),
                new Class<?>[]{Span.class},
                (p, method, args) -> {
                    switch (method.getName()) {
                        case "name" -> {
                            state.name = (String) args[0];
                            return p;
                        }
                        case "tag" -> {
                            state.tags.put(String.valueOf(args[0]), String.valueOf(args[1]));
                            return p;
                        }
                        case "start" -> {
                            state.started = true;
                            return p;
                        }
                        case "end" -> {
                            state.ended = true;
                            return null;
                        }
                        case "error" -> {
                            return p;
                        }
                        default -> {
                            return p;
                        }
                    }
                });
        state.proxy = proxy;
        return proxy;
    }

    private static final class RecordedSpan {
        final Span parent;
        final Map<String, String> tags = new LinkedHashMap<>();
        Span proxy;
        String name;
        boolean started;
        boolean ended;

        RecordedSpan(Span parent) {
            this.parent = parent;
        }
    }
}
