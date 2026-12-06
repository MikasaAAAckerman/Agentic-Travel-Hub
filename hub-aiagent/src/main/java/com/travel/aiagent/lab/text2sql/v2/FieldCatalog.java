package com.travel.aiagent.lab.text2sql.v2;

import com.travel.aiagent.lab.text2sql.v2.DslSpec.FilterOp;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 服务端字段白名单字典（Field Catalog）。
 *
 * <p>负责三件关键治理能力：
 * <ol>
 *   <li>把逻辑字段名（camelCase）安全映射为服务端常量 SQL 表达式，杜绝列名/表名注入</li>
 *   <li>管控每个字段的数据类型、允许的操作符、是否可查询/可分组/可聚合、是否脱敏</li>
 *   <li>严禁暴露敏感列（如 {@code email} 未登记进可查字典），命中未知或禁止字段时返还真实字段清单</li>
 * </ol>
 */
@Component
public class FieldCatalog {

    public enum ValueType {
        LONG, NUMBER, STRING, DATE
    }

    public record FieldMeta(
            String fieldKey,
            String label,
            String sqlExpr,
            ValueType valueType,
            Set<FilterOp> allowedOps,
            boolean selectable,
            boolean maskPhone,
            boolean groupable,
            boolean aggregatable
    ) {
        public Object parseTypedValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("字段 [" + fieldKey + "] 的过滤值不能为空");
            }
            String trimmed = raw.trim();
            return switch (valueType) {
                case LONG -> parseLong(trimmed);
                case NUMBER -> parseDecimal(trimmed);
                case DATE -> parseDate(trimmed);
                case STRING -> trimmed;
            };
        }

        private Long parseLong(String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("字段 [" + fieldKey + "] 要求整数，收到非法值：" + s);
            }
        }

        private BigDecimal parseDecimal(String s) {
            try {
                return new BigDecimal(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("字段 [" + fieldKey + "] 要求数值，收到非法值：" + s);
            }
        }

        private Date parseDate(String s) {
            try {
                return Date.valueOf(LocalDate.parse(s));
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("字段 [" + fieldKey + "] 要求日期 yyyy-MM-dd，收到非法值：" + s);
            }
        }
    }

    private static final Set<FilterOp> TEXT_OPS = EnumSet.of(FilterOp.EQ, FilterOp.NE, FilterOp.LIKE, FilterOp.IN);
    private static final Set<FilterOp> NUM_DATE_OPS = EnumSet.of(
            FilterOp.EQ, FilterOp.NE, FilterOp.GT, FilterOp.GTE, FilterOp.LT, FilterOp.LTE,
            FilterOp.BETWEEN, FilterOp.IS_NOT_NULL);
    private static final Set<FilterOp> ID_OPS = EnumSet.of(FilterOp.EQ, FilterOp.IN);

    private final Map<CrmEntity, Map<String, FieldMeta>> catalog = new EnumMap<>(CrmEntity.class);

    public FieldCatalog() {
        Map<String, FieldMeta> accountFields = new LinkedHashMap<>();
        register(accountFields, new FieldMeta("id", "客户ID", "a.id", ValueType.LONG, ID_OPS, true, false, true, true));
        registerAccountSharedFields(accountFields);
        register(accountFields, new FieldMeta("createdAt", "客户创建日期", "a.created_at", ValueType.DATE, NUM_DATE_OPS, true, false, false, true));
        catalog.put(CrmEntity.ACCOUNT, Map.copyOf(accountFields));

        Map<String, FieldMeta> contractFields = new LinkedHashMap<>();
        register(contractFields, new FieldMeta("accountId", "客户ID", "a.id", ValueType.LONG, ID_OPS, true, false, true, true));
        registerAccountSharedFields(contractFields);
        register(contractFields, new FieldMeta("contractId", "合同ID", "c.id", ValueType.LONG, ID_OPS, true, false, false, true));
        register(contractFields, new FieldMeta("contractNo", "合同编号", "c.contract_no", ValueType.STRING, TEXT_OPS, true, false, false, true));
        register(contractFields, new FieldMeta("contractTitle", "合同标题", "c.title", ValueType.STRING, TEXT_OPS, true, false, false, false));
        register(contractFields, new FieldMeta("amountWan", "合同金额(万元)", "c.amount_wan", ValueType.NUMBER, NUM_DATE_OPS, true, false, false, true));
        register(contractFields, new FieldMeta("signedAt", "合同签约日期", "c.signed_at", ValueType.DATE, NUM_DATE_OPS, true, false, false, true));
        register(contractFields, new FieldMeta("contractStatus", "合同状态", "c.status", ValueType.STRING, TEXT_OPS, true, false, true, false));
        catalog.put(CrmEntity.ACCOUNT_CONTRACT, Map.copyOf(contractFields));
    }

    private static void registerAccountSharedFields(Map<String, FieldMeta> target) {
        register(target, new FieldMeta("companyName", "公司名称", "a.company_name", ValueType.STRING, TEXT_OPS, true, false, true, false));
        register(target, new FieldMeta("industry", "所属行业", "a.industry", ValueType.STRING, TEXT_OPS, true, false, true, false));
        register(target, new FieldMeta("city", "所在城市", "a.city", ValueType.STRING, TEXT_OPS, true, false, true, false));
        register(target, new FieldMeta("paidAmount", "历史支付金额(元)", "a.paid_amount", ValueType.NUMBER, NUM_DATE_OPS, true, false, false, true));
        register(target, new FieldMeta("lastPaidAt", "最近支付日期", "a.last_paid_at", ValueType.DATE, NUM_DATE_OPS, true, false, false, true));
        // 手机号仅允许脱敏后投影展示，不允许当作精确过滤条件（防枚举探测）
        register(target, new FieldMeta("mobile", "脱敏手机号", "a.mobile", ValueType.STRING, EnumSet.noneOf(FilterOp.class), true, true, false, false));
        // 明确登记为不可查不可选，避免和“未知字段”混淆，同时彻底拦截对原始邮箱的读取
        register(target, new FieldMeta("email", "邮箱(禁止暴露)", "a.email", ValueType.STRING, EnumSet.noneOf(FilterOp.class), false, false, false, false));
    }

    private static void register(Map<String, FieldMeta> target, FieldMeta meta) {
        target.put(meta.fieldKey(), meta);
    }

    public FieldMeta requireField(CrmEntity entity, String fieldKey) {
        if (fieldKey == null || fieldKey.isBlank()) {
            throw new IllegalArgumentException("字段名不能为空。可用字段：" + describeAvailableFields(entity));
        }
        FieldMeta meta = catalog.getOrDefault(entity, Map.of()).get(fieldKey.trim());
        if (meta == null) {
            throw new IllegalArgumentException(
                    "视图 [" + entity.name() + "] 不存在字段 [" + fieldKey + "]。可用字段：" + describeAvailableFields(entity));
        }
        return meta;
    }

    public String describeAvailableFields(CrmEntity entity) {
        return catalog.getOrDefault(entity, Map.of()).values().stream()
                .filter(FieldMeta::selectable)
                .map(m -> m.fieldKey() + "(" + m.label() + ":" + m.valueType() + ")")
                .collect(Collectors.joining(", "));
    }
}
