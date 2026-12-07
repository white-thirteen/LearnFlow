package com.tianji.promotion.utils;

/**
 * 分布式锁 Fencing Token 线程上下文，用于在锁保护的临界区内透传单调递增令牌。
 */
public final class LockContext {

    private static final ThreadLocal<Long> TOKEN_HOLDER = new ThreadLocal<>();

    private LockContext() {
    }

    public static void setToken(Long token) {
        if (token == null) {
            TOKEN_HOLDER.remove();
        } else {
            TOKEN_HOLDER.set(token);
        }
    }

    public static Long getToken() {
        return TOKEN_HOLDER.get();
    }

    public static long requireToken() {
        Long token = TOKEN_HOLDER.get();
        if (token == null) {
            throw new IllegalStateException("当前线程未持有 Fencing Token");
        }
        return token;
    }

    public static void clear() {
        TOKEN_HOLDER.remove();
    }
}
