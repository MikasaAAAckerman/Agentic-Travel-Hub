package com.travel.aiagent.v6.grounding;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.travel.aiagent.task.TravelTaskRepository.TaskDraft;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GovernanceLogTest {
    private final Logger main = (Logger) LoggerFactory.getLogger(GovernanceLog.class);
    private final Logger detail = (Logger) LoggerFactory.getLogger("v6.grounding.detail");
    private final Level oldLevel = detail.getLevel();
    private final String prior = MDC.get("traceId");
    private final GovernanceLog audit = new GovernanceLog("guard-case");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>() {
        @Override protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    };

    @BeforeEach void capture() {
        logs.start();
        main.addAppender(logs);
        detail.addAppender(logs);
        detail.setLevel(Level.DEBUG);
        MDC.put("traceId", "outer");
    }

    @AfterEach void restore() {
        main.detachAppender(logs);
        detail.detachAppender(logs);
        detail.setLevel(oldLevel);
        logs.stop();
        if (prior == null) MDC.remove("traceId"); else MDC.put("traceId", prior);
    }

    private String messages(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
    }

    private GroundingModel model(String response) {
        Model model = mock(Model.class);
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(response).build())).build()));
        return new GroundingModel(model, (in, out) -> {});
    }

    @Test void explainsRejectedQuoteWithoutLoggingHistoryOrLeakingTrace() {
        var plan = PlanConstraints.extract(model("""
                [{"key":"food","turn":0,"quote":"不能吃花生","op":"SET","impact":"SAFETY"},
                 {"key":"food","turn":1,"quote":"吃什么都行","op":"REMOVE"}]
                """), List.of("不能吃花生，未引用的私人内容", "住宿不限"), audit).block();
        assertThat(plan.requiresClarification()).isTrue();
        assertThat(messages(Level.INFO)).contains("原文命中offset=0", "QUOTE_NOT_FOUND", "key=food")
                .doesNotContain("不能吃花生", "吃什么都行", "私人内容");
        assertThat(messages(Level.DEBUG)).contains("\"quote\":\"不能吃花生\"", "吃什么都行").doesNotContain("私人内容");
        assertThat(logs.list).allMatch(e -> "guard-case".equals(e.getMDCPropertyMap().get("traceId")));
        assertThat(MDC.get("traceId")).isEqualTo("outer");
    }

    @Test void distinguishesActualComparisonFromIncompleteCostsAndSkippedRules() {
        var plan = PlanConstraints.extract(null, List.of("总预算5000元，旅行日期4月1日至4月5日"), audit).block();
        plan.dates().check(List.of(new TaskDraft("广州", "4月6日", List.of())), audit);
        String tasks = """
                [{"destination":"广州","costsComplete":true,"costs":[{"id":"ticket","amount":5900,"currency":"CNY"}]}]
                """;
        BudgetTool.check(tasks, plan, audit, "写前复算");
        BudgetTool.check(tasks.replace("5900", "5000"), plan, audit, "写前复算");
        BudgetTool.check(tasks.replace("true", "false"), plan, audit, "写前复算");
        BudgetTool.check(tasks, null, audit, "写前复算");
        assertThat(messages(Level.INFO)).contains("plannedDate=4月6日 | VIOLATION", "4月1日至4月5日", "超出=900",
                "5000 <= 上限=5000", "costsComplete 未明确为 true", "NOT_APPLICABLE");
    }

    @Test void semanticLogsSeparateContradictionsFromUnsupportedJudgeQuotes() {
        var registry = new EvidenceRegistry();
        var rc = RuntimeContext.builder().put(EvidenceRegistry.class, registry).build();
        EvidenceRegistry.attach(rc, "hotel", EvidenceRegistry.Kind.TOOL_OUTPUT, "空", "不含早餐，未引用的详情");
        CitationReview.review(model("""
                [{"index":0,"quote":"不含早餐","verdict":"CONTRADICTED","basis":"否定"},
                 {"index":1,"quote":"免费晚餐","verdict":"SUPPORTED"}]
                """), registry, "含早餐 [F1]\n包晚饭 [F1]\n可退款 [F9]", audit).block();
        assertThat(messages(Level.INFO)).contains("CONTRADICTED", "比对维度=否定", "裁判引文未命中", "本轮未登记")
                .doesNotContain("含早餐", "免费晚餐", "包晚饭");
        assertThat(messages(Level.DEBUG)).contains("含早餐 [F1]", "不含早餐").doesNotContain("未引用的详情");
        detail.setLevel(Level.OFF);
        audit.detail("生效约束", Map.of("quote", "不应输出"));
        assertThat(messages(Level.DEBUG)).doesNotContain("不应输出");
    }
}
