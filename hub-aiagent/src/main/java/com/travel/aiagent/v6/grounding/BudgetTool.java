package com.travel.aiagent.v6.grounding;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.HashSet;

/** 按同一份定稿核算全程全员费用，绝不累加检索候选或上次重试的费用。 */
public final class BudgetTool {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public static final String FORMAT = "有总预算时每项须含 costsComplete:true 和 costs:[{id:全稿唯一费用编号,amount:该笔全程全员金额,currency:CNY}]，确认免费明确列0，不重复计费。";

    public record Check(boolean allowed, String message) {}

    @Tool(name = "checkPlanBudget", description = "核算已选定稿的人民币估算总额，非真实报价。" + FORMAT)
    public ToolResultBlock checkPlanBudget(@ToolParam(name = "tasksJson", description = "完整行程 JSON 数组，每项含 destination。" + FORMAT) String tasksJson,
                                            RuntimeContext context) {
        Check result = check(tasksJson, context.get(PlanConstraints.class), GovernanceLog.from(context), "主控预检");
        return result.allowed ? ToolResultBlock.text(result.message) : ToolResultBlock.error(result.message);
    }

    public static Check check(String tasksJson, PlanConstraints plan) {
        return check(tasksJson, plan, GovernanceLog.from(null), "独立核算");
    }

    public static Check check(String tasksJson, PlanConstraints plan, GovernanceLog audit, String stage) {
        if (plan != null && plan.requiresClarification()) {
            audit.info("{} | CLARIFY 拦截 | 存在待澄清约束，未执行预算比较", stage);
            return new Check(false, "CLARIFY 约束尚未核实，请先确认");
        }
        if (plan == null || plan.budgetCny() == null) {
            audit.info("{} | 预算 NOT_APPLICABLE | 未识别人民币总额上限，跳过", stage);
            return new Check(true, "NOT_APPLICABLE 无可核算的总预算上限");
        }
        audit.info("{} | 开始预算校验 | 全稿唯一费用合计 <= {} CNY，仅核算申报估值", stage, plan.budgetCny());
        var ids = new HashSet<String>();
        BigDecimal total = BigDecimal.ZERO;
        int item = 0, line = 0;
        try {
            var tasks = JSON.readTree(tasksJson);
            if (!tasks.isArray() || tasks.isEmpty()) return missing(audit, stage, 0, 0, "需要非空清单数组");
            for (var task : tasks) {
                item++;
                line = 0;
                if (task.path("destination").asText("").isBlank()) return missing(audit, stage, item, line, "缺少目的地");
                if (!task.path("costsComplete").booleanValue()) return missing(audit, stage, item, line, "costsComplete 未明确为 true");
                if (!task.path("costs").isArray() || task.path("costs").isEmpty()) return missing(audit, stage, item, line, "缺少费用明细");
                for (var cost : task.path("costs")) {
                    line++;
                    String id = cost.path("id").asText("").strip();
                    var value = cost.path("amount");
                    if (id.isEmpty()) return missing(audit, stage, item, line, "缺少费用编号");
                    if (!ids.add(id)) return missing(audit, stage, item, line, "全稿费用编号重复");
                    if (!"CNY".equals(cost.path("currency").asText())) return missing(audit, stage, item, line, "币种缺失或不是 CNY");
                    if (!value.isNumber() || !value.asText().matches("[0-9]{1,12}(?:\\.[0-9]{1,2})?"))
                        return missing(audit, stage, item, line, "金额须非负，整数最多12位，小数最多2位");
                    total = total.add(value.decimalValue());
                    audit.info("{} | 行程第{}项费用第{}笔 | 金额={} | 累计={}", stage, item, line, value.decimalValue(), total);
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            return missing(audit, stage, item, line, "JSON 解析失败");
        }
        boolean ok = total.compareTo(plan.budgetCny()) <= 0;
        audit.info("{} | {} | 估算={} {} 上限={} CNY | {}={}", stage, ok ? "预算通过，放行" : "BUDGET_EXCEEDED 拦截",
                total, ok ? "<=" : ">", plan.budgetCny(), ok ? "剩余" : "超出", total.subtract(plan.budgetCny()).abs());
        return new Check(ok, (ok ? "ESTIMATE_WITHIN_LIMIT" : "BUDGET_EXCEEDED 请调整已选项目")
                + " 全程估算=" + total + " 元，上限=" + plan.budgetCny() + " 元，仅按申报清单计算，未核实报价");
    }

    private static Check missing(GovernanceLog audit, String stage, int item, int line, String reason) {
        audit.info("{} | BUDGET_UNKNOWN 拦截 | 行程项={} | 费用序号={} | 依据={}", stage, item, line, reason);
        return new Check(false, "BUDGET_UNKNOWN 费用缺失、重复或币种/金额不可核算，请补查或澄清。" + FORMAT);
    }
}
