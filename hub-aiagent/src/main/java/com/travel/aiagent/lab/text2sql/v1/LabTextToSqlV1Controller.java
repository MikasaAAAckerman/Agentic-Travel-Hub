package com.travel.aiagent.lab.text2sql.v1;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 方案 B（v1 底线止血）实验测试接口。
 *
 * <p>模拟从认证头 {@code X-Lab-User-Id}（真实业务对应 OAuth Token 解析结果）读取当前登录人，
 * 绝不让用户或大模型在提问文本里覆盖归属身份。
 */
@RestController
@RequestMapping("/api/lab/text2sql/v1")
public class LabTextToSqlV1Controller {

    private final LabTextToSqlV1Service service;

    public LabTextToSqlV1Controller(LabTextToSqlV1Service service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public LabTextToSqlV1Service.ChatOutcome chat(
            @RequestHeader(value = "X-Lab-User-Id", defaultValue = "user-a") String userId,
            @RequestBody ChatRequest request) {
        return service.chat(userId, request.question());
    }

    @GetMapping("/results/{traceId}")
    public ResponseEntity<LabQueryResultHandleStore.StoredQueryResult> getResult(
            @PathVariable("traceId") String traceId) {
        return service.getStoredResult(traceId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record ChatRequest(String question) {
    }
}
