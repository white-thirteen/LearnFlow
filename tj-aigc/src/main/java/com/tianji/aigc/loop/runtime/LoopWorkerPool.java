package com.tianji.aigc.loop.runtime;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 不作为全局 Executor Bean 暴露，避免改变现有 @Async 的执行器选择。 */
public class LoopWorkerPool implements AutoCloseable {
    private final ThreadPoolTaskExecutor delegate = new ThreadPoolTaskExecutor();

    public LoopWorkerPool() {
        delegate.setCorePoolSize(2);
        delegate.setMaxPoolSize(2);
        delegate.setQueueCapacity(20);
        delegate.setThreadNamePrefix("agent-loop-");
        delegate.initialize();
    }

    public void execute(Runnable task) { delegate.execute(task); }
    @Override public void close() { delegate.shutdown(); }
}
