package com.travel.aiagent.lab.text2sql.v2;

import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupOutcome;
import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupStatus;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 方案二（v2 受控 Query DSL）实验接口。
 *
 * <p>相比 v1，结果拉取接口 {@code GET /results/{traceId}} 强制读取 {@code X-Lab-User-Id}
 * 并核对句柄归属人，发现跨用户窃取直接返回 {@code 403 Forbidden}。
 */
@RestController
@RequestMapping("/api/lab/text2sql/v2")
public class LabTextToSqlV2Controller {

    private final LabTextToSqlV2Service service;

    public LabTextToSqlV2Controller(LabTextToSqlV2Service service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public LabTextToSqlV2Service.ChatOutcome chat(
            @RequestHeader(value = "X-Lab-User-Id", defaultValue = "user-a") String userId,
            @RequestBody ChatRequest request) {
        return service.chat(userId, request.question());
    }

    @GetMapping("/results/{traceId}")
    public ResponseEntity<?> getResult(
            @RequestHeader(value = "X-Lab-User-Id", defaultValue = "user-a") String userId,
            @PathVariable("traceId") String traceId) {

        LookupOutcome outcome = service.getAuthorizedResult(traceId, userId);
        return switch (outcome.status()) {
            case FOUND -> ResponseEntity.ok(outcome.result());
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "NOT_FOUND", "message", "未找到该查询句柄：" + traceId));
            case FORBIDDEN -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "error", "FORBIDDEN_IDOR",
                            "message", "越权拦截：当前身份 [" + userId + "] 无权访问其他用户的查询结果句柄 " + traceId));
        };
    }

    public record ChatRequest(String question) {
    }
}
