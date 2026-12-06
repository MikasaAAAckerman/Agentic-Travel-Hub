package com.travel.aiagent.lab.text2sql.v2;

/**
 * Query DSL 支持的受控比较操作符与聚合函数定义。
 */
public final class DslSpec {

    private DslSpec() {
    }

    public enum FilterOp {
        EQ("="),
        NE("!="),
        GT(">"),
        GTE(">="),
        LT("<"),
        LTE("<="),
        LIKE("LIKE"),
        IN("IN"),
        BETWEEN("BETWEEN"),
        IS_NOT_NULL("IS NOT NULL");

        private final String sqlOperator;

        FilterOp(String sqlOperator) {
            this.sqlOperator = sqlOperator;
        }

        public String sqlOperator() {
            return sqlOperator;
        }

        public static FilterOp parseOrThrow(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("操作符 op 不能为空");
            }
            try {
                return FilterOp.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("不支持的操作符 op=" + raw);
            }
        }
    }

    public enum AggregateFunc {
        COUNT,
        SUM,
        AVG,
        MAX,
        MIN;

        public static AggregateFunc parseOrThrow(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("聚合函数 func 不能为空");
            }
            try {
                return AggregateFunc.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("不支持的聚合函数 func=" + raw + "，仅允许 COUNT/SUM/AVG/MAX/MIN");
            }
        }
    }
}
