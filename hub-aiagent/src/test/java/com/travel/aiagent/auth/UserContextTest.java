package com.travel.aiagent.auth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserContextTest {

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void sessionKeyIsDecimalAccountId() {
        UserAccount account = new UserAccount(42L, "yonghu", "默认用户");
        assertThat(account.sessionKey()).isEqualTo("42");
    }

    @Test
    void requireFailsWhenTheRequestHasNoUser() {
        assertThatThrownBy(UserContext::require)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void clearDropsTheThreadLocal() {
        UserContext.set(new UserAccount(1L, "hongdou", "红豆"));
        UserContext.clear();
        assertThat(UserContext.get()).isNull();
    }

    @Test
    void bearerPrefixIsCaseInsensitive() {
        assertThat(AuthService.bearerToken("bearer abc")).isEqualTo("abc");
        assertThat(AuthService.bearerToken("Token abc")).isNull();
        assertThat(AuthService.bearerToken(null)).isNull();
    }
}
