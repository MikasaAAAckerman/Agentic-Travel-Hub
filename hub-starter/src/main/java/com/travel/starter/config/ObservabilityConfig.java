package com.travel.starter.config;

import io.micrometer.observation.ObservationPredicate;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * 可观测性过滤配置。
 *
 * <p>Prometheus 每隔数秒抓取 {@code /actuator/prometheus} 会被 Spring MVC 的
 * {@code ServerHttpObservationFilter} 包装成 Observation，进而在 Jaeger 中刷屏产生大量噪音 Trace。
 * 通过 {@link ObservationPredicate} 将 {@code /actuator/**} 端点排除在链路与 HTTP 观测之外，
 * 同时不影响 {@code /actuator/prometheus} 正常吐出业务指标（Agent / LLM / JVM）。
 */
@Configuration
public class ObservabilityConfig {

    @Bean
    public ObservationPredicate excludeActuatorObservations() {
        return (observationName, context) -> {
            if (context instanceof ServerRequestObservationContext serverContext) {
                HttpServletRequest request = serverContext.getCarrier();
                if (request != null) {
                    String uri = request.getRequestURI();
                    if (uri != null && (uri.equals("/actuator") || uri.startsWith("/actuator/"))) {
                        return false;
                    }
                }
            }
            return true;
        };
    }
}
