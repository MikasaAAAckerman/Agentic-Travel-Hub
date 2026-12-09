package com.travel.starter.controller;

import com.travel.aiagent.auth.UserContext;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.common.constant.ServiceResponseTypeEnum;
import com.travel.starter.vo.ServiceResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 弹窗点选用的确定性接口。身份来自登录态，不走模型。
 */
@RestController
@RequestMapping("/api/travel-tasks")
public class TravelTaskController {

    private final TravelTaskRepository repository;

    public TravelTaskController(TravelTaskRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public ServiceResponse<List<TravelTaskRepository.TravelTaskRow>> list(
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId) {
        return ServiceResponse.success(repository.list(UserContext.require().sessionKey(), sessionId));
    }

    @PatchMapping("/{id}/status")
    public ResponseEntity<ServiceResponse<String>> updateStatus(
            @PathVariable("id") long id,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId,
            @RequestBody StatusRequest request) {
        TravelTaskRepository.StatusChange change = repository.changeStatus(
                UserContext.require().sessionKey(),
                sessionId,
                id,
                null,
                request.status() == null ? "" : request.status());
        if ("UPDATED".equals(change.kind())) {
            return ResponseEntity.ok(ServiceResponse.success(change.message()));
        }
        ServiceResponse<String> body = new ServiceResponse<>();
        body.setCode(ServiceResponseTypeEnum.BAD_REQUEST.getCode());
        body.setMessage(change.message());
        return ResponseEntity.badRequest().body(body);
    }

    public record StatusRequest(String status) {
    }
}
