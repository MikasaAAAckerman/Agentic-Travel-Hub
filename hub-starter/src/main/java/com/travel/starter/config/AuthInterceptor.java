package com.travel.starter.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.auth.AuthService;
import com.travel.aiagent.auth.UserAccount;
import com.travel.aiagent.auth.UserContext;
import com.travel.common.constant.ServiceResponseTypeEnum;
import com.travel.starter.vo.ServiceResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 保护 {@code /api/aiagent/**}。登录态只写进当前请求线程，请求结束必须清掉。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final AuthService authService;
    private final ObjectMapper objectMapper;

    public AuthInterceptor(AuthService authService, ObjectMapper objectMapper) {
        this.authService = authService;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String token = AuthService.bearerToken(request.getHeader("Authorization"));
        UserAccount account = authService.authenticate(token);
        if (account == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            ServiceResponse<Void> body = new ServiceResponse<>();
            body.setCode(ServiceResponseTypeEnum.UNAUTHORIZED.getCode());
            body.setMessage(ServiceResponseTypeEnum.UNAUTHORIZED.getMessage());
            objectMapper.writeValue(response.getWriter(), body);
            return false;
        }
        UserContext.set(account);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContext.clear();
    }
}
