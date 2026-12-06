package com.travel.aiagent.lab.text2sql.v3;

import com.travel.aiagent.lab.text2sql.v2.ResultHandleStore.LookupOutcome;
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
 * 方案三（v3 自由 Text-to-SQL + JSqlParser AST 重写 + PG RLS）实验接口。
 */
@RestController
@RequestMapping("/api/lab/text2sql/v3")
public class LabTextToSqlV3Controller {

    private final LabTextToSqlV3Service service;

    public LabTextToSqlV3Controller(LabTextToSqlV3Service service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public LabTextToSqlV3Service.ChatOutcome chat(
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

    @GetMapping("/schema")
    public Map<String, String> getLiveSchema() {
        return Map.of("schemaPromptBlock", service.getCurrentSchemaText());
    }

    public record ChatRequest(String question) {
    }
}
