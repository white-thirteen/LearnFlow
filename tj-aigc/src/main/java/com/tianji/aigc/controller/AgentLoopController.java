package com.tianji.aigc.controller;

import com.tianji.aigc.loop.dto.AgentRunInputRequest;
import com.tianji.aigc.loop.dto.AgentRunRecoverRequest;
import com.tianji.aigc.loop.dto.ApprovalDecisionRequest;
import com.tianji.aigc.loop.dto.StartRefundRunCommand;
import com.tianji.aigc.loop.dto.StartRefundRunRequest;
import com.tianji.aigc.loop.enums.ApprovalDecision;
import com.tianji.aigc.loop.service.ApprovalService;
import com.tianji.aigc.loop.service.LoopFacade;
import com.tianji.aigc.loop.vo.AgentApprovalVO;
import com.tianji.aigc.loop.vo.AgentRunVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Agent Loop 的 HTTP 入口，负责接收请求，业务校验和状态推进交给应用服务。
 * <p>建议阅读顺序：start → LoopFacade.start → RunRecoveryService.dispatch
 * → AgentLoopRunner.resume → callModel → processTools。
 * 遇到人工审核后，从 decide → ApprovalService.decide → dispatch → resume 接着阅读。
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "tj.ai.loop", name = "enabled", havingValue = "true")
public class AgentLoopController {
    private final LoopFacade runs;
    private final ApprovalService approvals;

    /** 创建退款运行并返回当前视图；模型和工具随后在后台执行，前端通过 get 轮询进度。 */
    @PostMapping("/agent-runs/refund")
    public AgentRunVO start(@Valid @RequestBody StartRefundRunRequest request) {
        return runs.start(new StartRefundRunCommand(request.sessionId(), request.clientRequestId(), request.orderDetailId(),
                request.question(), !Boolean.FALSE.equals(request.draftRequested())));
    }

    /** 查询持久化进度，不会触发模型调用或主动推进任务。 */
    @GetMapping("/agent-runs/{id}")
    public AgentRunVO get(@PathVariable String id) { return runs.get(id); }

    /** 在 WAITING_INPUT 时补充信息，沿用原 runId，重新进入模型决策阶段。 */
    @PostMapping("/agent-runs/{id}/input")
    public AgentRunVO input(@PathVariable String id, @Valid @RequestBody AgentRunInputRequest input) {
        return runs.input(id, input.expectedVersion(), input.orderDetailId(), input.question());
    }

    /** 取消当前用户的任务，并使待审核单和旧执行者的租约失效。 */
    @PostMapping("/agent-runs/{id}/cancel")
    public AgentRunVO cancel(@PathVariable String id) { return runs.cancel(id); }

    /** 审核人员核对不明确的草稿执行结果后，恢复原操作；区别于正常的审核后自动继续。 */
    @PostMapping("/agent-runs/{id}/recover")
    public AgentRunVO recover(@PathVariable String id, @Valid @RequestBody AgentRunRecoverRequest input) {
        return runs.recover(id, input.expectedVersion());
    }

    @GetMapping("/agent-approvals")
    public List<AgentApprovalVO> pending(@RequestParam(defaultValue = "30") int limit) { return approvals.pending(limit); }

    @GetMapping("/agent-approvals/{id}")
    public AgentApprovalVO approval(@PathVariable String id) { return approvals.get(id); }

    /** 保存审核决定，再调度原运行；expectedVersion 对应审核单版本，不是运行版本。 */
    @PostMapping("/agent-approvals/{id}/decision")
    public AgentApprovalVO decide(@PathVariable String id, @Valid @RequestBody ApprovalDecisionRequest request) {
        return approvals.decide(id, request.decision() == ApprovalDecision.APPROVE, request.expectedVersion(), request.comment());
    }
}
