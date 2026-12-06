package com.travel.aiagent.lab.text2sql.v1;

import java.time.LocalDate;

/**
 * 最小列投影与敏感字段脱敏后的客户摘要视图。
 *
 * <p>禁止 {@code SELECT *}，不向模型或上层返回原始手机号、邮箱及内部归属人字段。
 */
public record AccountSummaryVO(
        Long id,
        String companyName,
        String industry,
        String city,
        String maskedMobile,
        LocalDate createdAt
) {

    /**
     * 仅保留前 3 位与后 4 位手机号，防御 PII 进大模型上下文。
     */
    public static String maskMobile(String raw) {
        if (raw == null || raw.length() < 7) {
            return "***";
        }
        return raw.substring(0, 3) + "****" + raw.substring(raw.length() - 4);
    }
}
