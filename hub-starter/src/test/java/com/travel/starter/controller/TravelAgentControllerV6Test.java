package com.travel.starter.controller;

import com.travel.aiagent.auth.UserAccount;
import com.travel.aiagent.auth.UserContext;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.v6.HarnessTravelEngine;
import com.travel.aiagent.v6.hook.ObservabilityHook;
import com.travel.aiagent.v6.hook.ObservabilityRunState;
import com.travel.aiagent.v6.tool.TravelRunScope;
import com.travel.starter.config.ObservabilityConfig;
import com.travel.starter.vo.ServiceResponse;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.hook.PreReasoningEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("单测：TravelAgentController /chat/stream/v6 与 OTel Span 兼容性")
class TravelAgentControllerV6Test {

    private HarnessTravelEngine v6Engine;
    private AgentSessionRegistry sessionRegistry;
    private TravelAgentController controller;

    @BeforeEach
    void setUp() {
        v6Engine = mock(HarnessTravelEngine.class);
        sessionRegistry = new AgentSessionRegistry();
        controller = new TravelAgentController();
        ReflectionTestUtils.setField(controller, "v6Engine", v6Engine);
        ReflectionTestUtils.setField(controller, "agentSessionRegistry", sessionRegistry);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("chatStreamV6 校验登录身份、透传 traceId 并流式转发 v6 引擎输出")
    void streamsV6WithUserContextSessionKey() {
        UserContext.set(new UserAccount(7L, "azuki", "红豆"));
        when(v6Engine.executeStream("规划大阪两日游", "7", "sess_v6", "tr-v6-1"))
                .thenReturn(Flux.just(
                        "🧠 第 1 轮思考中...\n",
                        "\n🎉 最终规划完成：\n大阪推荐道顿堀与大阪城。",
                        HarnessTravelEngine.SSE_TASKS_UPDATED_SIGNAL
                ));

        List<String> frames = controller.chatStreamV6("规划大阪两日游", "sess_v6", "tr-v6-1")
                .collectList()
                .block(Duration.ofSeconds(5));

        assertThat(frames).isNotNull();
        assertThat(frames.get(0)).contains("[V6 · AgentScope Harness]");
        assertThat(frames).contains(
                "🧠 第 1 轮思考中...\n",
                "\n🎉 最终规划完成：\n大阪推荐道顿堀与大阪城。",
                HarnessTravelEngine.SSE_TASKS_UPDATED_SIGNAL
        );
        verify(v6Engine).executeStream("规划大阪两日游", "7", "sess_v6", "tr-v6-1");
    }

    @Test
    @DisplayName("未登录调用 chatStreamV6 立即拒绝")
    void rejectsMissingUserContext() {
        assertThatThrownBy(() -> controller.chatStreamV6("你好", "s1", "tr-unauth"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("登录用户");
    }

    @Test
    @DisplayName("stop(traceId) 可协作取消进行中的 v6 会话并关闭 SSE 流")
    void stopCancelsActiveV6Session() {
        UserContext.set(new UserAccount(9L, "tester", "测试"));
        Sinks.Many<String> neverEnding = Sinks.many().unicast().onBackpressureBuffer();
        when(v6Engine.executeStream("长任务", "9", "s_stop", "tr-stop-v6"))
                .thenReturn(neverEnding.asFlux());

        Flux<String> sseFlux = controller.chatStreamV6("长任务", "s_stop", "tr-stop-v6");
        List<String> received = new CopyOnWriteArrayList<>();
        sseFlux.subscribe(received::add);

        ServiceResponse<Void> response = controller.stop("tr-stop-v6");

        assertThat(response.getCode()).isEqualTo(200);
        assertThat(sessionRegistry.remove("tr-stop-v6")).isNull();
        assertThat(received).isNotEmpty();
        assertThat(received.get(0)).contains("[V6 · AgentScope Harness]");
    }

    @Test
    @DisplayName("首帧回调立即停止：取消句柄已注册，不再启动引擎")
    void stopOnFirstFramePreventsStartup() {
        UserContext.set(new UserAccount(9L, "tester", "测试"));
        List<String> frames = controller.chatStreamV6("任务", "s", "fast")
                .doOnNext(frame -> controller.stop("fast"))
                .collectList().block(Duration.ofSeconds(3));
        assertThat(frames).hasSize(1);
        org.mockito.Mockito.verifyNoInteractions(v6Engine);
        assertThat(sessionRegistry.remove("fast")).isNull();
    }

    @Test
    @DisplayName("客户端断开和主动停止都取消引擎，重复请求不会覆盖原句柄")
    void propagatesDisconnectAndStop() throws InterruptedException {
        UserContext.set(new UserAccount(9L, "tester", "测试"));
        for (String id : List.of("disconnect", "stop")) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch cancelled = new CountDownLatch(1);
            when(v6Engine.executeStream("任务", "9", "s", id)).thenReturn(Flux.<String>never()
                    .doOnCancel(cancelled::countDown).doOnRequest(n -> started.countDown()));
            var subscription = controller.chatStreamV6("任务", "s", id).subscribe();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(controller.chatStreamV6("任务", "s", id).blockLast(Duration.ofSeconds(2)))
                    .contains("重复");
            if (id.equals("stop")) {
                controller.stop(id);
            } else {
                subscription.dispose();
            }
            assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(sessionRegistry.remove(id)).isNull();
        }
    }

    @Test
    @DisplayName("Micrometer OTel Bridge 与 ObservabilityHook 联调导出 Span 无版本冲突")
    void otelBridgeExportsSpansFromObservabilityHookCleanly() {
        List<SpanData> exported = new CopyOnWriteArrayList<>();
        SpanExporter exporter = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                exported.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };

        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build()) {
            OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            OtelTracer otelTracer = new OtelTracer(
                    sdk.getTracer("travel-v6-test"),
                    new OtelCurrentTraceContext(),
                    event -> {
                    });

            ObservabilityRunState state = new ObservabilityRunState(
                    new TravelRunScope("7", "s_otel", 11L, "tr-otel"), null);
            ObservabilityHook hook = new ObservabilityHook(otelTracer, null, state, traceId -> false);
            Agent agent = mock(Agent.class);
            when(agent.getName()).thenReturn("travel-harness-v6");
            Msg msg = Msg.builder()
                    .role(MsgRole.ASSISTANT)
                    .content(TextBlock.builder().text("ok").build())
                    .usage(new ChatUsage(12, 8, 0.01))
                    .build();

            hook.onEvent(new PreCallEvent(agent, List.of())).block();
            hook.onEvent(new PreReasoningEvent(agent, "deepseek-chat", GenerateOptions.builder().build(), List.of())).block();
            hook.onEvent(new PostReasoningEvent(agent, "deepseek-chat", GenerateOptions.builder().build(), msg)).block();
            hook.onEvent(new PostCallEvent(agent, msg)).block();

            assertThat(exported).extracting(SpanData::getName)
                    .containsExactlyInAnyOrder("Reasoning.travel-harness-v6#1", "Agent.travel-harness-v6");
        }

        ObservationPredicate predicate = new ObservabilityConfig().excludeActuatorObservations();
        ServerRequestObservationContext v6Ctx = new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", "/api/aiagent/chat/stream/v6"),
                new MockHttpServletResponse());
        assertThat(predicate.test("http.server.requests", v6Ctx)).isTrue();
    }
}
