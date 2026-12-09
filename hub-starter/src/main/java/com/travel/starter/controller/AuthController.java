package com.travel.starter.controller;

import com.travel.aiagent.auth.AuthService;
import com.travel.aiagent.auth.UserAccount;
import com.travel.common.constant.ServiceResponseTypeEnum;
import com.travel.starter.vo.ServiceResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * 演示登录。不走 {@link com.travel.starter.config.AuthInterceptor}，自己读 Authorization。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ResponseEntity<ServiceResponse<LoginView>> login(@RequestBody LoginRequest request) {
        AuthService.LoginResult result = authService.login(request.username(), request.password());
        if (result == null) {
            return ResponseEntity.status(401).body(error(ServiceResponseTypeEnum.UNAUTHORIZED.getCode(), "账号或密码错误"));
        }
        UserAccount account = result.account();
        return ResponseEntity.ok(ServiceResponse.success(new LoginView(
                account.sessionKey(),
                account.username(),
                account.displayName(),
                result.token(),
                result.expiresAt())));
    }

    @GetMapping("/me")
    public ResponseEntity<ServiceResponse<LoginView>> me(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        UserAccount account = authService.authenticate(AuthService.bearerToken(authorization));
        if (account == null) {
            return ResponseEntity.status(401).body(error(ServiceResponseTypeEnum.UNAUTHORIZED.getCode(),
                    ServiceResponseTypeEnum.UNAUTHORIZED.getMessage()));
        }
        return ResponseEntity.ok(ServiceResponse.success(new LoginView(
                account.sessionKey(),
                account.username(),
                account.displayName(),
                null,
                null)));
    }

    @PostMapping("/logout")
    public ServiceResponse<Void> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        authService.logout(AuthService.bearerToken(authorization));
        return ServiceResponse.success();
    }

    private static <T> ServiceResponse<T> error(int code, String message) {
        ServiceResponse<T> body = new ServiceResponse<>();
        body.setCode(code);
        body.setMessage(message);
        return body;
    }

    public record LoginRequest(String username, String password) {
    }

    public record LoginView(String userId, String username, String displayName, String token, Instant expiresAt) {
    }
}
