package com.travel.aiagent.lab.text2sql.v2;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * Query DSL 嵌套结构对象（带严格未知属性拒斥注解）。
 */
public final class DslRequests {

    private DslRequests() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static class FilterCondition {

        @ToolParam(description = "逻辑字段名，如 companyName、city、paidAmount、amountWan、signedAt")
        private String field;

        @ToolParam(description = "操作符：EQ/NE/GT/GTE/LT/LTE/LIKE/IN/BETWEEN/IS_NOT_NULL")
        private String op;

        @ToolParam(required = false, description = "比较值（IN 时填 values；IS_NOT_NULL 时可省略）")
        private String value;

        @ToolParam(required = false, description = "仅 BETWEEN 时使用的区间上限值")
        private String valueTo;

        @ToolParam(required = false, description = "仅 IN 时使用的多值列表")
        private List<String> values;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static class MetricSpec {

        @ToolParam(description = "聚合函数：COUNT / SUM / AVG / MAX / MIN")
        private String func;

        @ToolParam(description = "被聚合的逻辑字段名；COUNT 时可传 id / accountId / contractNo")
        private String field;

        @ToolParam(required = false, description = "结果列别名（仅字母数字下划线），如 totalAmountWan")
        private String alias;
    }
}
