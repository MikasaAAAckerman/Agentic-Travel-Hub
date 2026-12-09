package com.travel.starter.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("单测：ObservabilityConfig 过滤 /actuator/** 噪音 Trace")
class ObservabilityConfigTest {

    private final ObservationPredicate predicate = new ObservabilityConfig().excludeActuatorObservations();

    @Test
    @DisplayName("Prometheus 与健康检查等 /actuator/** 请求返回 false，不再上报 Jaeger")
    void excludesActuatorRequests() {
        ServerRequestObservationContext prometheusCtx = new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", "/actuator/prometheus"),
                new MockHttpServletResponse()
        );
        ServerRequestObservationContext healthCtx = new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", "/actuator/health"),
                new MockHttpServletResponse()
        );

        assertThat(predicate.test("http.server.requests", prometheusCtx)).isFalse();
        assertThat(predicate.test("http.server.requests", healthCtx)).isFalse();
    }

    @Test
    @DisplayName("正常业务接口与非 HTTP 观测（如 Agent / pg_vector Span）不受影响，返回 true")
    void keepsBusinessAndCustomObservations() {
        ServerRequestObservationContext chatCtx = new ServerRequestObservationContext(
                new MockHttpServletRequest("GET", "/api/aiagent/chat/stream/v3"),
                new MockHttpServletResponse()
        );
        Observation.Context customCtx = new Observation.Context();

        assertThat(predicate.test("http.server.requests", chatCtx)).isTrue();
        assertThat(predicate.test("agent.planner", customCtx)).isTrue();
    }
}
