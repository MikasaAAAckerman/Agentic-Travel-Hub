package com.travel.aiagent.auth;

/**
 * 已登录用户。不含口令。
 *
 * @param id          {@code user_account.id}
 * @param username    登录名
 * @param displayName 界面展示名
 */
public record UserAccount(long id, String username, String displayName) {

    /** 业务表与记忆组件里的 {@code user_id} 存的就是这个字符串。 */
    public String sessionKey() {
        return Long.toString(id);
    }
}
