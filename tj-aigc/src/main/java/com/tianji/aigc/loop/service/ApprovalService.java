package com.tianji.aigc.loop.service;

import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.repository.CheckpointStore;
import com.tianji.aigc.loop.runtime.RunRecoveryService;
import com.tianji.aigc.loop.security.LoopAccess;
import com.tianji.aigc.loop.vo.AgentApprovalVO;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Objects;

import static com.tianji.aigc.loop.domain.AgentRun.*;

@RequiredArgsConstructor
public class ApprovalService {
    private final CheckpointStore store;
    private final LoopAccess access;
    private final RunRecoveryService recovery;

    public AgentApprovalVO get(String id) {
        access.reviewer();
        return view(store.get(store.approvalRun(id)), id);
    }

    public List<AgentApprovalVO> pending(int limit) {
        access.reviewer();
        return store.approvalIds(Math.max(1, Math.min(limit, 100))).stream()
                .map(id -> view(store.get(store.approvalRun(id)), id)).toList();
    }

    /**
     * 接受审核人的决定，原子保存审核记录、调用状态和运行状态，再调度原运行。
     * 下一站 dispatch → resume → processTools；保留原 phase/游标，不重新让模型选择工具。
     * expectedVersion 使用审核单自身版本，相同决定重试直接复用已保存的结果。
     */
    public AgentApprovalVO decide(String id, boolean approve, long expectedVersion, String comment) {
        Long reviewer = access.reviewer();
        String runId = store.approvalRun(id);
        // mutate 持有运行行锁，并让旧租约失效，避免审核决定和其他状态修改相互覆盖。
        var result = store.mutate(runId, run -> {
            var approval = find(run, id);
            var desired = approve ? ApprovalStatus.APPROVED : ApprovalStatus.REJECTED;
            // 无变更时 mutate 不递增版本或租约 token，重复审核请求不会打断已经恢复的工作者。
            if (approval.getStatus() == desired) return; // 相同决定幂等，不重新执行。
            if (approval.getVersion() != expectedVersion || approval.getStatus() != ApprovalStatus.PENDING
                    || run.getStatus() != AgentStatus.WAITING_APPROVAL || approval.getExpiresAt() <= System.currentTimeMillis())
                throw new LoopException(409, "审核已处理、已过期或版本冲突");
            // 批准只对这一个调用及其参数有效，不能给整个 Agent 或后续调用授权。
            var call = run.getCalls().stream().filter(c -> c.getId().equals(approval.getCallId())).findFirst().orElseThrow();
            if (!Objects.equals(call.getApprovalId(), id) || !Objects.equals(call.getArgumentsDigest(), approval.getArgumentsDigest()))
                throw new LoopException(409, "待审核参数已变化");
            approval.setStatus(desired);
            approval.setVersion(approval.getVersion() + 1);
            approval.setReviewerId(reviewer);
            approval.setComment(comment);
            approval.setDecidedAt(System.currentTimeMillis());
            // 拒绝时也恢复运行，由策略读取 REJECTED，再让运行器写入 DENIED 工具结果。
            call.setStatus(approve ? ToolStatus.APPROVED : ToolStatus.WAITING_APPROVAL);
            run.setStatus(AgentStatus.RUNNING);
            run.setAnswer(null);
        });
        // 决定已落库后才调度；此时即使调度失败，定时扫描也能继续发现 RUNNING 任务。
        recovery.dispatch(runId);
        return view(result, id);
    }

    private Approval find(AgentRun run, String id) {
        return run.getApprovals().stream().filter(a -> a.getId().equals(id)).findFirst().orElseThrow(() -> new LoopException(404, "审核单不存在"));
    }

    private AgentApprovalVO view(AgentRun run, String id) {
        var a = find(run, id);
        var call = run.getCalls().stream().filter(c -> c.getId().equals(a.getCallId())).findFirst().orElseThrow();
        return new AgentApprovalVO(id, run.getId(), run.getUserId(), call.getName(), call.getArguments(), a.getOrder(),
                a.getStatus(), a.getVersion(), a.getExpiresAt(), a.getReviewerId(), a.getComment());
    }
}
