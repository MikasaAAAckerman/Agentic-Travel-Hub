package com.travel.aiagent.auth;

import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * 演示登录。口令明文比对；令牌是 32 字节随机串，落库后才能注销。
 */
@Service
public class AuthService {

    public static final Duration TOKEN_TTL = Duration.ofDays(7);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final AuthRepository authRepository;

    public AuthService(AuthRepository authRepository) {
        this.authRepository = authRepository;
    }

    public LoginResult login(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return null;
        }
        UserAccount account = authRepository.findByUsernameAndPassword(username.trim(), password);
        if (account == null) {
            return null;
        }
        String token = newToken();
        Instant expiresAt = Instant.now().plus(TOKEN_TTL);
        authRepository.insertToken(token, account.id(), expiresAt);
        return new LoginResult(account, token, expiresAt);
    }

    public UserAccount authenticate(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        return authRepository.findByValidToken(token.trim(), Instant.now());
    }

    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        authRepository.deleteToken(token.trim());
    }

    public static String bearerToken(String authorizationHeader) {
        if (authorizationHeader == null) {
            return null;
        }
        String prefix = "Bearer ";
        if (authorizationHeader.regionMatches(true, 0, prefix, 0, prefix.length())) {
            String token = authorizationHeader.substring(prefix.length()).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public record LoginResult(UserAccount account, String token, Instant expiresAt) {
    }
}
