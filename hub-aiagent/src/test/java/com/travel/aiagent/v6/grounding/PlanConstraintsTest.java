package com.travel.aiagent.v6.grounding;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlanConstraintsTest {
    private static GroundingModel stub(String output) {
        Model model = mock(Model.class);
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(output).build())).build()));
        return new GroundingModel(model, (input, result) -> {});
    }

    @Test
    void replaysUpdatesAndRevocationsWithoutGlobalState() {
        var plan = PlanConstraints.extract(stub("""
                [{"turn":0,"op":"SET","key":"food.spicy","quote":"不吃辣","impact":"PREFERENCE"},
                 {"turn":1,"op":"REMOVE","key":"food.spicy","quote":"能吃辣了"},
                 {"turn":1,"op":"REMOVE","key":"dates","quote":"取消日期限制"},
                 {"turn":2,"op":"SET","key":"budget","quote":"改成6000元","impact":"COST"}]
                """), List.of("旅行日期4月1日至4月5日，总预算5000元，不吃辣", "取消日期限制，能吃辣了", "改成6000元", "继续安排")).block();
        assertThat(plan.active()).containsOnlyKeys("budget");
        assertThat(plan.budgetCny()).isEqualByComparingTo("6000");
        assertThat(plan.dates().quote()).isNull();
        assertThat(plan.requiresClarification()).isFalse();
        assertThat(PlanConstraints.extract(stub("[]"), List.of("继续安排")).block().active()).isEmpty();
    }

    @Test
    void explicitBudgetRemovalDoesNotRevokeOtherConstraints() {
        var plan = PlanConstraints.extract(stub("[{\"turn\":1,\"op\":\"REMOVE\",\"key\":\"budget\",\"quote\":\"取消总预算限制\"}]"),
                List.of("总预算5000元，旅行日期4月1日至4月5日", "取消总预算限制")).block();
        assertThat(plan.requiresClarification()).isFalse();
        assertThat(plan.budgetCny()).isNull();
        assertThat(plan.dates().quote()).isNotNull();
        assertThat(PlanConstraints.extract(stub("[]"), List.of("总预算5000 美元")).block().budgetCny()).isNull();
    }

    @Test
    void newTripResetsOldWindowAndHonorsTheSameTurn() {
        var plan = PlanConstraints.extract(stub("[{\"turn\":1,\"op\":\"RESET\",\"key\":\"trip\",\"quote\":\"新行程\"}]"),
                List.of("预算5000元", "新行程，旅行日期4月1日至4月5日")).block();
        assertThat(plan.budgetCny()).isNull();
        assertThat(plan.dates().quote()).isEqualTo("4月1日至4月5日");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{}", "[{\"turn\":0,\"op\":\"REMOVE\",\"key\":\"budget\",\"quote\":\"取消预算\"}]",
            "[{\"turn\":1,\"op\":\"REMOVE\",\"key\":\"budget\",\"quote\":\"取消预算\"}]"})
    void invalidOrNegatedRevocationDoesNotWeakenBudget(String response) {
        var plan = PlanConstraints.extract(stub(response), List.of("总预算5000元", "不要取消预算")).block();
        assertThat(plan.budgetCny()).isEqualByComparingTo("5000");
        assertThat(plan.requiresClarification()).isTrue();
        assertThat(BudgetTool.check("[]", plan).allowed()).isFalse();
    }

    @Test
    void distinguishesExactBoundaryFromMissingAndDuplicateEstimates() {
        var plan = PlanConstraints.extract(stub("[]"), List.of("总预算0.30元")).block();
        String json = """
                [{"destination":"广州","costsComplete":true,"costs":[
                {"id":"A","amount":0.1,"currency":"CNY"},{"id":"B","amount":0.2,"currency":"CNY"}]}]
                """;
        assertThat(BudgetTool.check(json, plan).allowed()).isTrue();
        for (String invalid : List.of(json.replace("B", "A"), json.replace("true", "false"), json.replace("0.2", "-1"),
                json.replace("CNY", "USD"), "[]", "[{}]", json.replace("0.2", "0.201"))) {
            assertThat(BudgetTool.check(invalid, plan).message()).as(invalid).contains("BUDGET_UNKNOWN");
        }
    }

    @Test
    void checksContradictionUnknownAndFabricatedEvidenceSpan() {
        var registry = new EvidenceRegistry();
        var context = RuntimeContext.builder().put(EvidenceRegistry.class, registry).build();
        EvidenceRegistry.attach(context, "hotel", EvidenceRegistry.Kind.TOOL_OUTPUT, "不含早餐", "不含早餐");
        var summary = CitationReview.review(stub("""
                [{"index":0,"verdict":"CONTRADICTED","quote":"不含早餐"},
                 {"index":1,"verdict":"SUPPORTED","quote":"含晚餐"},
                 {"index":2,"verdict":"SUPPORTED","quote":"不含早餐"}]
                """), registry, "含早餐 [F1]\n含晚餐 [F1]\n不含早餐 [F1]\n有泳池 [F99]").block();
        assertThat(summary).isEqualTo(new CitationReview.Summary(1, 1, 2));
        assertThat(CitationReview.review(stub("bad"), registry, "含早餐 [F1]").block().unknown()).isOne();
    }
}
