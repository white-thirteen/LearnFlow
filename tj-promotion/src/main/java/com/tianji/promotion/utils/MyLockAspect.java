package com.tianji.promotion.utils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.redisson.api.RLock;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@Aspect
@RequiredArgsConstructor
public class MyLockAspect implements Ordered {

    private final MyLockFactory lockFactory;

    @Around("@annotation(myLock)")
    public Object tryLock(ProceedingJoinPoint pjp, MyLock myLock) throws Throwable {
        // 1.创建锁对象
        RLock lock = lockFactory.getLock(myLock.lockType(), myLock.name());
        // 2.尝试获取锁
        boolean isLock = myLock.lockStrategy().tryLock(lock, myLock);
        // 3.判断是否成功
        if(!isLock) {
            // 3.1.失败，快速结束
            return null;
        }
        Long previousToken = LockContext.getToken();
        try {
            // 3.2.成功，生成单调递增 Fencing Token 并写入线程上下文
            if (myLock.fencing()) {
                long token = lockFactory.nextFencingToken(myLock.name());
                LockContext.setToken(token);
            }
            // 3.3.执行业务
            return pjp.proceed();
        } finally {
            // 4.恢复/清理 Fencing Token 上下文
            LockContext.setToken(previousToken);
            // 5.仅当当前线程仍持有锁时才释放，防止阻塞超时后误删或抛 IllegalMonitorStateException
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            } else {
                log.warn("分布式锁已超时释放或不再由当前线程持有，跳过 unlock，lockName={}", myLock.name());
            }
        }
    }

    @Override
    public int getOrder() {
        return 0;
    }
}
