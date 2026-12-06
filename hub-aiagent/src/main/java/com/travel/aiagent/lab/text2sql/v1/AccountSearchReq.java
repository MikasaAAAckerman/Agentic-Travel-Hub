package com.travel.aiagent.lab.text2sql.v1;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.tool.annotation.ToolParam;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * 方案一（底线止血）：严格受限的固定客户查询入参。
 *
 * <p>核心防线：
 * <ul>
 *   <li>{@code @JsonIgnoreProperties(ignoreUnknown = false)}：拒绝大模型编造不存在的过滤字段（防止“静默丢条件”）</li>
 *   <li>刻意不包含 {@code creatorId}（只能从后端认证上下文 {@code ToolContext} 注入）</li>
 *   <li>刻意不包含合同金额/支付金额/跨表条件 —— 用于真实演示固定 Tool 的边界与拒答逻辑</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = false)
public class AccountSearchReq {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 20;

    @ToolParam(required = false, description = "客户公司名称关键字（模糊匹配，如“星辰”）")
    private String companyName;

    @ToolParam(required = false, description = "所属行业精确或关键字（如“人工智能”、“跨境电商”）")
    private String industry;

    @ToolParam(required = false, description = "所在城市（精确匹配，如“广州”、“深圳”）")
    private String city;

    @ToolParam(required = false, description = "客户创建起始日期（含当天），严格格式 yyyy-MM-dd，例如 2026-06-01")
    private String createdAfter;

    @ToolParam(required = false, description = "最大返回条数，范围 1~20，默认 20")
    private Integer limit;

    /**
     * 防空条件拖库：至少必须有一个实质性业务筛选条件。
     */
    public boolean hasAtLeastOneFilter() {
        return isNotBlank(companyName)
                || isNotBlank(industry)
                || isNotBlank(city)
                || isNotBlank(createdAfter);
    }

    /**
     * 解析并校验 {@code createdAfter}；非法日期格式直接抛出显式异常，绝不静默跳过。
     */
    public LocalDate parseCreatedAfterOrNull() {
        if (!isNotBlank(createdAfter)) {
            return null;
        }
        try {
            return LocalDate.parse(createdAfter.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("createdAfter 日期格式非法（要求 yyyy-MM-dd）：" + createdAfter);
        }
    }

    public int effectiveLimit() {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
