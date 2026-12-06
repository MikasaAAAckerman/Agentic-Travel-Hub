package com.travel.aiagent.lab.text2sql.v2;

import com.travel.aiagent.lab.text2sql.v2.DslRequests.FilterCondition;
import com.travel.aiagent.lab.text2sql.v2.DslRequests.MetricSpec;
import com.travel.aiagent.lab.text2sql.v2.DslSpec.AggregateFunc;
import com.travel.aiagent.lab.text2sql.v2.DslSpec.FilterOp;
import com.travel.aiagent.lab.text2sql.v2.FieldCatalog.FieldMeta;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 纯函数 DSL 编译器：把经过白名单校验的 Query DSL 编译为参数化 SQL。
 *
 * <p>所有表名、列名、操作符、聚合函数全部来自服务端枚举与 {@link FieldCatalog}，
 * 所有业务参数与 {@code creatorId} 全部走 {@code ?} 占位符绑定，从编译期根绝 SQL 注入。
 */
@Slf4j
@Component
public class DslQueryCompiler {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;
    private static final Pattern SAFE_ALIAS = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{0,39}$");

    private final FieldCatalog fieldCatalog;

    public DslQueryCompiler(FieldCatalog fieldCatalog) {
        this.fieldCatalog = fieldCatalog;
    }

    public record CompiledQuery(
            String dataSql,
            List<Object> dataParams,
            String countSql,
            List<Object> countParams,
            List<ColumnBinding> columns,
            String appliedFiltersDesc
    ) {
    }

    public record ColumnBinding(String outputKey, boolean maskPhone) {
    }

    public CompiledQuery compileDetailQuery(
            String creatorId,
            String rawEntity,
            List<FilterCondition> filters,
            List<String> selectFields,
            String sortBy,
            String sortDir,
            Boolean allowEmptyFilters,
            Integer limit) {

        requireCreator(creatorId);
        CrmEntity entity = CrmEntity.parseOrThrow(rawEntity);
        List<FilterCondition> safeFilters = filters == null ? List.of() : filters;

        if (safeFilters.isEmpty() && !Boolean.TRUE.equals(allowEmptyFilters)) {
            throw new IllegalArgumentException(
                    "filters 为空。若用户明确要求查看全部数据且确认未遗漏任何条件，请显式传入 allowEmptyFilters=true；否则禁止空条件查询。");
        }

        List<String> effectiveSelects = (selectFields == null || selectFields.isEmpty())
                ? entity.defaultSelectFields()
                : selectFields;
        List<FieldMeta> selectMetas = resolveSelectableFields(entity, effectiveSelects);

        WhereClause where = buildWhereClause(creatorId, entity, safeFilters);

        String effectiveSortKey = (sortBy == null || sortBy.isBlank()) ? entity.defaultSortField() : sortBy.trim();
        FieldMeta sortMeta = fieldCatalog.requireField(entity, effectiveSortKey);
        if (!sortMeta.selectable()) {
            throw new IllegalArgumentException("敏感字段 [" + effectiveSortKey + "] 禁止用于排序探测");
        }
        String dir = normalizeSortDir(sortDir);
        int effectiveLimit = normalizeLimit(limit);

        String selectExprs = selectMetas.stream()
                .map(m -> m.sqlExpr() + " AS " + quoteAlias(m.fieldKey()))
                .collect(Collectors.joining(", "));

        String baseWhereSql = " FROM " + entity.fromClause() + " WHERE " + where.sql();
        String dataSql = "SELECT " + selectExprs + baseWhereSql
                + " ORDER BY " + sortMeta.sqlExpr() + " " + dir + " LIMIT ?";
        List<Object> dataParams = new ArrayList<>(where.params());
        dataParams.add(effectiveLimit);

        String countSql = "SELECT COUNT(*)" + baseWhereSql;
        List<ColumnBinding> columns = selectMetas.stream()
                .map(m -> new ColumnBinding(m.fieldKey(), m.maskPhone()))
                .toList();

        String desc = where.desc() + " | limit=" + effectiveLimit;
        return new CompiledQuery(dataSql, List.copyOf(dataParams), countSql, List.copyOf(where.params()), columns, desc);
    }

    public CompiledQuery compileAggregateQuery(
            String creatorId,
            String rawEntity,
            List<String> groupByFields,
            List<MetricSpec> metrics,
            List<FilterCondition> filters,
            Boolean allowEmptyFilters,
            String sortDir,
            Integer limit) {
        log.info(" 进入compileAggregateQuery，开始准备拼接SQL ");
        requireCreator(creatorId);
        CrmEntity entity = CrmEntity.parseOrThrow(rawEntity);
        if (metrics == null || metrics.isEmpty()) {
            throw new IllegalArgumentException("聚合查询至少需要一个 metrics 指标（如 COUNT / SUM / AVG / MAX / MIN）");
        }

        List<FilterCondition> safeFilters = filters == null ? List.of() : filters;
        if (safeFilters.isEmpty() && !Boolean.TRUE.equals(allowEmptyFilters)) {
            throw new IllegalArgumentException(
                    "filters 为空。若用户明确要统计全部记录，请显式传入 allowEmptyFilters=true。");
        }

        List<String> safeGroups = groupByFields == null ? List.of() : groupByFields;
        List<FieldMeta> groupMetas = new ArrayList<>();
        for (String g : safeGroups) {
            FieldMeta meta = fieldCatalog.requireField(entity, g);
            if (!meta.groupable() || !meta.selectable()) {
                throw new IllegalArgumentException("字段 [" + meta.fieldKey() + "] 不允许用于 GROUP BY 分组");
            }
            groupMetas.add(meta);
        }

        List<String> selectParts = new ArrayList<>();
        List<ColumnBinding> columns = new ArrayList<>();
        for (FieldMeta gm : groupMetas) {
            selectParts.add(gm.sqlExpr() + " AS " + quoteAlias(gm.fieldKey()));
            columns.add(new ColumnBinding(gm.fieldKey(), false));
        }

        String orderMetricExpr = null;
        Set<String> usedAliases = new LinkedHashSet<>();
        for (int i = 0; i < metrics.size(); i++) {
            MetricSpec m = metrics.get(i);
            AggregateFunc func = AggregateFunc.parseOrThrow(m.getFunc());
            FieldMeta metricMeta = fieldCatalog.requireField(entity, m.getField());
            if (!metricMeta.aggregatable()) {
                throw new IllegalArgumentException("字段 [" + metricMeta.fieldKey() + "] 不允许做数值聚合");
            }
            if (func != AggregateFunc.COUNT && metricMeta.valueType() == FieldCatalog.ValueType.STRING) {
                throw new IllegalArgumentException("文本字段 [" + metricMeta.fieldKey() + "] 仅支持 COUNT");
            }

            String defaultAlias = func.name().toLowerCase() + "_" + metricMeta.fieldKey();
            String alias = (m.getAlias() == null || m.getAlias().isBlank()) ? defaultAlias : m.getAlias().trim();
            if (!SAFE_ALIAS.matcher(alias).matches()) {
                throw new IllegalArgumentException("指标别名非法：" + alias);
            }
            if (!usedAliases.add(alias)) {
                alias = alias + "_" + (i + 1);
            }

            String aggExpr = switch (func) {
                case COUNT -> "COUNT(" + metricMeta.sqlExpr() + ")";
                case SUM -> "COALESCE(SUM(" + metricMeta.sqlExpr() + "), 0)";
                case AVG -> "ROUND(COALESCE(AVG(" + metricMeta.sqlExpr() + "), 0), 2)";
                case MAX -> "MAX(" + metricMeta.sqlExpr() + ")";
                case MIN -> "MIN(" + metricMeta.sqlExpr() + ")";
            };
            selectParts.add(aggExpr + " AS " + quoteAlias(alias));
            columns.add(new ColumnBinding(alias, false));
            if (orderMetricExpr == null) {
                orderMetricExpr = aggExpr;
            }
        }

        WhereClause where = buildWhereClause(creatorId, entity, safeFilters);
        int effectiveLimit = normalizeLimit(limit);
        String dir = normalizeSortDir(sortDir);

        StringBuilder dataSql = new StringBuilder("SELECT ")
                .append(String.join(", ", selectParts))
                .append(" FROM ").append(entity.fromClause())
                .append(" WHERE ").append(where.sql());

        if (!groupMetas.isEmpty()) {
            dataSql.append(" GROUP BY ").append(
                    groupMetas.stream().map(FieldMeta::sqlExpr).collect(Collectors.joining(", ")));
        }
        if (orderMetricExpr != null) {
            dataSql.append(" ORDER BY ").append(orderMetricExpr).append(" ").append(dir);
        }
        dataSql.append(" LIMIT ?");

        List<Object> dataParams = new ArrayList<>(where.params());
        dataParams.add(effectiveLimit);

        String desc = where.desc() + (safeGroups.isEmpty() ? "" : " | groupBy=" + safeGroups) + " | limit=" + effectiveLimit;
        return new CompiledQuery(dataSql.toString(), List.copyOf(dataParams), null, List.of(), columns, desc);
    }

    private WhereClause buildWhereClause(String creatorId, CrmEntity entity, List<FilterCondition> filters) {
        StringBuilder sql = new StringBuilder(entity.tenantWhereClause());
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < entity.tenantParamCount(); i++) {
            params.add(creatorId);
        }

        List<String> descParts = new ArrayList<>();
        for (FilterCondition cond : filters) {
            if (cond == null) {
                continue;
            }
            FieldMeta meta = fieldCatalog.requireField(entity, cond.getField());
            FilterOp op = FilterOp.parseOrThrow(cond.getOp());
            if (!meta.allowedOps().contains(op)) {
                throw new IllegalArgumentException(
                        "字段 [" + meta.fieldKey() + "] 不支持操作符 [" + op + "]，允许的操作符：" + meta.allowedOps());
            }

            switch (op) {
                case IS_NOT_NULL -> {
                    sql.append(" AND ").append(meta.sqlExpr()).append(" IS NOT NULL");
                    descParts.add(meta.fieldKey() + " IS_NOT_NULL");
                }
                case LIKE -> {
                    if (meta.valueType() != FieldCatalog.ValueType.STRING) {
                        throw new IllegalArgumentException("仅文本字段支持 LIKE");
                    }
                    Object val = meta.parseTypedValue(cond.getValue());
                    sql.append(" AND ").append(meta.sqlExpr()).append(" LIKE ?");
                    params.add("%" + val + "%");
                    descParts.add(meta.fieldKey() + "~" + val);
                }
                case BETWEEN -> {
                    Object low = meta.parseTypedValue(cond.getValue());
                    Object high = meta.parseTypedValue(cond.getValueTo());
                    sql.append(" AND ").append(meta.sqlExpr()).append(" BETWEEN ? AND ?");
                    params.add(low);
                    params.add(high);
                    descParts.add(meta.fieldKey() + " BETWEEN [" + low + ", " + high + "]");
                }
                case IN -> {
                    List<String> rawVals = cond.getValues();
                    if ((rawVals == null || rawVals.isEmpty()) && cond.getValue() != null && !cond.getValue().isBlank()) {
                        rawVals = List.of(cond.getValue().split(","));
                    }
                    if (rawVals == null || rawVals.isEmpty()) {
                        throw new IllegalArgumentException("IN 操作符必须提供非空 values 列表");
                    }
                    List<Object> typedVals = rawVals.stream().map(meta::parseTypedValue).toList();
                    String placeholders = typedVals.stream().map(v -> "?").collect(Collectors.joining(", "));
                    sql.append(" AND ").append(meta.sqlExpr()).append(" IN (").append(placeholders).append(")");
                    params.addAll(typedVals);
                    descParts.add(meta.fieldKey() + " IN " + typedVals);
                }
                case EQ, NE, GT, GTE, LT, LTE -> {
                    Object val = meta.parseTypedValue(cond.getValue());
                    sql.append(" AND ").append(meta.sqlExpr()).append(" ").append(op.sqlOperator()).append(" ?");
                    params.add(val);
                    descParts.add(meta.fieldKey() + " " + op.sqlOperator() + " " + val);
                }
            }
        }

        String desc = descParts.isEmpty()
                ? "全量分页浏览(" + entity.name() + ")"
                : String.join(" AND ", descParts);
        return new WhereClause(sql.toString(), params, desc);
    }

    private List<FieldMeta> resolveSelectableFields(CrmEntity entity, List<String> fields) {
        List<FieldMeta> result = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (String f : fields) {
            FieldMeta meta = fieldCatalog.requireField(entity, f);
            if (!meta.selectable()) {
                throw new IllegalArgumentException("字段 [" + meta.fieldKey() + "] 属于敏感受限列，禁止查询暴露");
            }
            if (dedup.add(meta.fieldKey())) {
                result.add(meta);
            }
        }
        return result;
    }

    private static String normalizeSortDir(String sortDir) {
        if (sortDir == null || sortDir.isBlank()) {
            return "DESC";
        }
        String upper = sortDir.trim().toUpperCase();
        if (!"ASC".equals(upper) && !"DESC".equals(upper)) {
            throw new IllegalArgumentException("排序方向 sortDir 仅允许 ASC 或 DESC");
        }
        return upper;
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static void requireCreator(String creatorId) {
        if (creatorId == null || creatorId.isBlank()) {
            throw new IllegalArgumentException("认证归属人 creatorId 不能为空");
        }
    }

    private static String quoteAlias(String alias) {
        if (!SAFE_ALIAS.matcher(alias).matches()) {
            throw new IllegalArgumentException("列别名非法：" + alias);
        }
        return "\"" + alias + "\"";
    }

    private record WhereClause(String sql, List<Object> params, String desc) {
    }
}
