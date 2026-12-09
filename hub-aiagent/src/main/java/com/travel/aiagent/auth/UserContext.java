package com.travel.aiagent.auth;

/**
 * 当前请求线程上的登录用户。
 *
 * <p>只允许在进入异步调度之前读取，然后把 {@link UserAccount#sessionKey()} 放进方法参数、
 * Graph state 或 ToolContext。图线程、工具线程里禁止再读这里——拦截器会在请求结束时清掉。
 */
public final class UserContext {

    private static final ThreadLocal<UserAccount> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(UserAccount account) {
        HOLDER.set(account);
    }

    public static UserAccount get() {
        return HOLDER.get();
    }

    public static UserAccount require() {
        UserAccount account = HOLDER.get();
        if (account == null) {
            throw new IllegalStateException("当前请求没有登录用户");
        }
        return account;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
