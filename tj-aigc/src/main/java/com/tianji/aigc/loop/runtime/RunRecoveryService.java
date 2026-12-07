package com.tianji.aigc.loop.runtime;

import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.aigc.loop.repository.CheckpointStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@RequiredArgsConstructor
public class RunRecoveryService {
    private final CheckpointStore store;
    private final AgentLoopRunner runner;
    private final LoopWorkerPool workers;
    private final Set<String> submitted = ConcurrentHashMap.newKeySet();

    /**
     * 将已持久化的运行提交给本机线程池，下一站是 AgentLoopRunner.resume。
     * 创建、补充输入、审核决定和定时扫描都通过此入口调度。
     */
    public void dispatch(String id) {
        // submitted 只减少本进程内的重复提交；跨实例是否能执行，由 store.claim 的数据库租约决定。
        if (!submitted.add(id)) return;
        try {
            workers.execute(() -> {
                try { runner.resume(id); }
                catch (Exception e) { log.warn("运行调度失败，持久化任务将重试, runId={}", id, e); }
                finally { submitted.remove(id); }
            });
        } catch (RuntimeException busy) {
            submitted.remove(id);
            log.debug("运行线程池繁忙，等待下一次任务扫描");
        }
    }

    /**
     * 定时处理等待过期，并重新调度 CREATED/RUNNING 且无有效租约的运行。
     * 服务重启或即时调度失败后，从数据库发现任务；未过期的待审核任务保持等待。
     */
    @Scheduled(fixedDelayString = "${tj.ai.loop.scan-interval-ms:2000}")
    public void scan() {
        try {
            for (String id : store.waiting()) {
                var run = store.get(id);
                if (run.getWaitingUntil() > System.currentTimeMillis()) continue;
                // 上面的查询可能已经过时，因此持有运行行锁后再检查一次状态和等待期限。
                store.mutate(id, latest -> {
                    if ((latest.getStatus() == AgentStatus.WAITING_APPROVAL || latest.getStatus() == AgentStatus.WAITING_INPUT)
                            && latest.getWaitingUntil() <= System.currentTimeMillis()) {
                        latest.setStatus(AgentStatus.EXPIRED);
                        latest.setResultType("WAIT_EXPIRED");
                        latest.setAnswer("等待审核或补充信息已过期，请重新发起。");
                        latest.getApprovals().stream().filter(a -> a.getStatus() == AgentRun.ApprovalStatus.PENDING).forEach(a -> {
                            a.setStatus(AgentRun.ApprovalStatus.EXPIRED);
                            a.setVersion(a.getVersion() + 1);
                        });
                    }
                });
            }
            store.runnable().forEach(this::dispatch);
        } catch (Exception e) { log.warn("Agent Loop 扫描失败，请检查 agent_loop.sql 是否已初始化", e); }
    }
}
