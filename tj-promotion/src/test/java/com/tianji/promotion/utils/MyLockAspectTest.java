package com.tianji.promotion.utils;

import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MyLockAspectTest {

    private final AtomicLong seq = new AtomicLong(0);
    private final AtomicInteger unlockCount = new AtomicInteger(0);
    private final AtomicBoolean heldByCurrentThread = new AtomicBoolean(true);
    private final AtomicBoolean tryLockResult = new AtomicBoolean(true);

    private MyLockAspect aspect;

    @BeforeEach
    void setUp() {
        LockContext.clear();
        seq.set(0);
        unlockCount.set(0);
        heldByCurrentThread.set(true);
        tryLockResult.set(true);

        RLock rLock = (RLock) Proxy.newProxyInstance(
                RLock.class.getClassLoader(),
                new Class<?>[]{RLock.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "tryLock" -> tryLockResult.get();
                    case "isHeldByCurrentThread" -> heldByCurrentThread.get();
                    case "unlock" -> {
                        unlockCount.incrementAndGet();
                        yield null;
                    }
                    default -> null;
                }
        );

        RedissonClient redissonClient = (RedissonClient) Proxy.newProxyInstance(
                RedissonClient.class.getClassLoader(),
                new Class<?>[]{RedissonClient.class},
                (proxy, method, args) -> {
                    if ("getAtomicLong".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                RAtomicLong.class.getClassLoader(),
                                new Class<?>[]{RAtomicLong.class},
                                (p, m, a) -> "incrementAndGet".equals(m.getName()) ? seq.incrementAndGet() : 0L
                        );
                    }
                    return null;
                }
        );

        MyLockFactory lockFactory = new MyLockFactory(redissonClient) {
            @Override
            public RLock getLock(MyLockType lockType, String name) {
                return rLock;
            }
        };
        aspect = new MyLockAspect(lockFactory);
    }

    @AfterEach
    void tearDown() {
        LockContext.clear();
    }

    private MyLock mockMyLock(String name, boolean fencing) {
        return (MyLock) Proxy.newProxyInstance(
                MyLock.class.getClassLoader(),
                new Class<?>[]{MyLock.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "name" -> name;
                    case "waitTime" -> 1L;
                    case "leaseTime" -> 5L;
                    case "unit" -> TimeUnit.SECONDS;
                    case "lockType" -> MyLockType.RE_ENTRANT_LOCK;
                    case "lockStrategy" -> MyLockStrategy.SKIP_AFTER_RETRY_TIMEOUT;
                    case "fencing" -> fencing;
                    default -> null;
                }
        );
    }

    private ProceedingJoinPoint joinPointWithAction(Runnable action, Object result) {
        return (ProceedingJoinPoint) Proxy.newProxyInstance(
                ProceedingJoinPoint.class.getClassLoader(),
                new Class<?>[]{ProceedingJoinPoint.class},
                (proxy, method, args) -> {
                    if ("proceed".equals(method.getName())) {
                        action.run();
                        return result;
                    }
                    return null;
                }
        );
    }

    @Test
    void tryLock_shouldGenerateMonotonicFencingTokenAndCleanup() throws Throwable {
        List<Long> tokensInBiz = new ArrayList<>();
        MyLock myLock = mockMyLock("lock:test:1", true);

        Object res1 = aspect.tryLock(joinPointWithAction(() -> tokensInBiz.add(LockContext.requireToken()), "ok1"), myLock);
        Object res2 = aspect.tryLock(joinPointWithAction(() -> tokensInBiz.add(LockContext.requireToken()), "ok2"), myLock);

        assertEquals("ok1", res1);
        assertEquals("ok2", res2);
        assertEquals(List.of(1L, 2L), tokensInBiz);
        assertNull(LockContext.getToken());
        assertEquals(2, unlockCount.get());
    }

    @Test
    void tryLock_shouldSkipUnlockWhenLockExpiredBeforeFinally() throws Throwable {
        MyLock myLock = mockMyLock("lock:test:timeout", true);
        ProceedingJoinPoint pjp = joinPointWithAction(() -> {
            assertNotNull(LockContext.getToken());
            // 模拟业务阻塞超时，锁已过期被 Redis 释放，不再由当前线程持有
            heldByCurrentThread.set(false);
        }, "done");

        Object res = aspect.tryLock(pjp, myLock);

        assertEquals("done", res);
        assertEquals(0, unlockCount.get());
        assertNull(LockContext.getToken());
    }

    @Test
    void tryLock_shouldRestoreOuterFencingTokenOnNestedLock() throws Throwable {
        MyLock outerLock = mockMyLock("lock:outer", true);
        MyLock innerLock = mockMyLock("lock:inner", true);
        List<Long> observed = new ArrayList<>();

        ProceedingJoinPoint outerPjp = joinPointWithAction(() -> {
            observed.add(LockContext.requireToken()); // token 1
            try {
                aspect.tryLock(joinPointWithAction(() -> {
                    observed.add(LockContext.requireToken()); // token 2
                }, null), innerLock);
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
            observed.add(LockContext.requireToken()); // 恢复为 token 1
        }, "outer-ok");

        Object res = aspect.tryLock(outerPjp, outerLock);

        assertEquals("outer-ok", res);
        assertEquals(List.of(1L, 2L, 1L), observed);
        assertNull(LockContext.getToken());
    }

    @Test
    void tryLock_shouldNotSetTokenWhenLockFailed() throws Throwable {
        tryLockResult.set(false);
        MyLock myLock = mockMyLock("lock:fail", true);

        Object res = aspect.tryLock(joinPointWithAction(() -> fail("不应进入业务"), "never"), myLock);

        assertNull(res);
        assertNull(LockContext.getToken());
        assertEquals(0, unlockCount.get());
    }
}
