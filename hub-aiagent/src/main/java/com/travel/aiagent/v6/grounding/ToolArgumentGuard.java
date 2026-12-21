package com.travel.aiagent.v6.grounding;

import io.agentscope.core.agent.RuntimeContext;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/** 只按已知工具契约判断，历史准点率、比价趋势等检索日期不等同实际行程。 */
public final class ToolArgumentGuard {
    private ToolArgumentGuard() {}

    public static String violation(String tool, Map<String, Object> input, RuntimeContext context) {
        var audit = GovernanceLog.from(context);
        String error = validate(tool, input, context, audit);
        if (error != null) audit.info("工具前置过滤 | tool={} | INVALID_ARGUMENT 拦截，未调用工具 | 依据={}", tool, error);
        return error;
    }

    private static String validate(String tool, Map<String, Object> input, RuntimeContext context, GovernanceLog audit) {
        boolean hotel = "hotelAvailabilityQueryTool".equals(tool);
        String positive = switch (tool) {
            case "hotelAvailabilityQueryTool", "largeGroupGatheringTool" -> "guestCount";
            case "businessTravelPackingTool", "luggageSpaceOutfitTool" -> "days";
            default -> null;
        };
        if (positive != null) {
            try {
                int value = new BigDecimal(String.valueOf(input.get(positive))).intValueExact();
                audit.info("工具前置过滤 | tool={} | {}={} | 要求正整数", tool, positive, value);
                if (value <= 0) return positive + " 必须大于0";
            } catch (ArithmeticException | NumberFormatException e) {
                return positive + " 必须是正整数";
            }
        }
        List<String> fields = switch (tool) {
            case "hotelAvailabilityQueryTool" -> List.of("checkInDate", "checkOutDate");
            case "museumReservationAndClosureTool" -> List.of("targetDate");
            case "localMarketAndBazaarTool", "festivalAndLightShowTool", "flightAvailabilityAndPriceTool",
                 "turbulenceForecastTool", "ferryAndWaterwayTool" -> List.of("date");
            default -> List.of();
        };
        ConstraintStore dates = context == null ? null : context.get(ConstraintStore.class);
        if (fields.isEmpty() && positive == null) {
            audit.info("工具前置过滤 | tool={} | NOT_APPLICABLE 无对应参数规则，跳过", tool);
            return null;
        }
        LocalDate previous = null;
        for (String field : fields) {
            String value = String.valueOf(input.get(field));
            try {
                LocalDate date = LocalDate.parse(value);
                audit.info("工具前置过滤 | tool={} | {}={} | 适用区间={}", tool, field, date,
                        dates == null || dates.quote() == null ? "无，仅校验格式和顺序" : dates.quote());
                if (hotel && previous != null && !date.isAfter(previous)) return "离店日期必须晚于入住日期";
                previous = date;
            } catch (DateTimeParseException e) {
                return field + " 需要有效的 YYYY-MM-DD 日期";
            }
            if (dates != null) {
                var result = dates.checkDate(value, " 参数=" + field + " 允许范围=" + dates.quote());
                if (result.blocked()) return result.feedback();
            }
        }
        audit.info("工具前置过滤 | tool={} | PASS 已接入参数规则通过，放行", tool);
        return null;
    }
}
