package com.tianji.aigc.loop.runtime;

import com.tianji.aigc.loop.config.LoopProperties;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.gateway.LoopModelGateway;
import com.tianji.aigc.loop.gateway.RefundBusinessGateway;
import com.tianji.aigc.loop.repository.CheckpointStore;
import com.tianji.aigc.loop.support.LoopJson;
import com.tianji.aigc.loop.support.LoopMessages;
import com.tianji.aigc.loop.tool.ToolExecutePolicy;
import com.tianji.aigc.loop.tool.ToolExecutor;
import com.tianji.aigc.loop.tool.ToolRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;

import static com.tianji.aigc.loop.domain.AgentRun.*;

/**
 * 显式 Agent Loop：模型负责提出工具调用，运行器负责校验、执行、暂停和持久化。
 * <p>主路径：resume → callModel → processTools → callModel，直到结束或进入等待状态。
 * 所有任务数据都在 AgentRun 中；本类不依赖保存 Java 调用栈来恢复任务。
 */
@Slf4j
@RequiredArgsConstructor
public class AgentLoopRunner {
    private final CheckpointStore store;
    private final LoopProperties properties;
    private final LoopModelGateway model;
    private final ToolRegistry registry;
    private final ToolExecutePolicy policy;
    private final ToolExecutor executor;
    private final RefundBusinessGateway business;
    private final LoopJson json;

    /**
     * 首次执行与恢复共用的后台入口，由 RunRecoveryService.dispatch 调用。
     * 先领取数据库租约，再按快照中的 phase 和 nextToolIndex 继续执行。
     * 遇到等待输入、等待审核或终态时退出循环并释放租约，工作线程无需一直等待。
     */
    public void resume(String runId) {
        // 1. 只有可运行且没有有效租约的任务能被领取；重复调度或待审核任务会在此返回。
        AgentRun run = store.claim(runId, UUID.randomUUID().toString());
        if (run == null) return;
        try {
            if (run.getSchemaVersion() != 1 || !"refund-tools-v1".equals(run.getToolsVersion())
                    || !"refund-policy-v1".equals(run.getPolicyVersion())) throw new LoopException(409, "运行快照版本不兼容");
            // 2. status 决定能否推进，phase 决定推进哪一步；审核恢复后通常仍在 PROCESS_TOOL_CALLS。
            while (run.getStatus() == AgentStatus.RUNNING) {
                guard(run);
                if (run.getActiveMs() >= properties.getActiveBudgetMs()) {
                    finish(run, AgentStatus.EXPIRED, "LIMIT_REACHED", "累计执行时间已达到上限");
                    break;
                }
                if (run.getPhase() == Phase.CALL_MODEL) callModel(run);
                else if (run.getPhase() == Phase.PROCESS_TOOL_CALLS) processTools(run);
                else throw new IllegalStateException("不支持的执行阶段");
            }
        } catch (Exception error) {
            // 取消、版本变化或失效工作者不能覆盖新的运行状态。
            try {
                var current = store.get(runId);
                if (current.getLeaseToken() == run.getLeaseToken() && current.getStatus() == AgentStatus.RUNNING) {
                    run.setError(error instanceof LoopException ? error.getMessage() : "Agent 执行失败，请查看服务日志或运行记录");
                    boolean exhausted = run.getActiveMs() >= properties.getActiveBudgetMs();
                    run.setStatus(exhausted ? AgentStatus.EXPIRED : AgentStatus.FAILED);
                    run.setResultType(exhausted ? "LIMIT_REACHED" : "EXECUTION_ERROR");
                    store.commit(run);
                }
            } catch (Exception saveError) { log.warn("运行失败状态未提交，将由租约恢复处理, runId={}", runId, saveError); }
            log.warn("退款运行中断, runId={}", runId, error);
        } finally {
            store.release(run);
        }
    }

    /**
     * 执行一轮模型决策：有工具调用则保存整批请求并切换阶段，无工具调用则判断回答或追问。
     * LoopModelGateway.call 已关闭框架自动执行工具，实际执行统一走 processTools。
     */
    private void callModel(AgentRun run) {
        if (run.getModelCalls() >= properties.getMaxModelCalls()) {
            finish(run, AgentStatus.EXPIRED, "LIMIT_REACHED", "模型调用次数已达到上限");
            return;
        }
        run.setModelCalls(run.getModelCalls() + 1);
        store.commit(run); // 调用前预留预算，重启不能重置计数。
        // 保留完整 ChatResponse，不能只取文本，否则会丢失工具名称、参数和 toolCallId。
        ChatResponse response = timed(run, () -> model.call(run), properties.getModelTimeoutMs());
        if (response == null || response.getResults().size() != 1 || response.getResult().getOutput() == null)
            throw new IllegalStateException("模型响应为空或候选数量不符合约定");
        // 截断等异常结束不能当作完整决策执行，避免使用不完整的工具参数或答案。
        String reason = response.getResult().getMetadata().getFinishReason();
        if (reason != null && !(reason.equalsIgnoreCase("stop") || reason.equalsIgnoreCase("tool_calls")))
            throw new IllegalStateException("模型响应未完整结束: " + reason);
        var output = response.getResult().getOutput();
        if (output.hasToolCalls()) {
            if (output.getToolCalls().size() > properties.getMaxToolCalls() - run.getToolCalls()) {
                finish(run, AgentStatus.EXPIRED, "LIMIT_REACHED", "工具调用批次超过剩余预算");
                return;
            }
            var ids = new HashSet<String>();
            for (var call : output.getToolCalls()) {
                if (call.id() == null || call.id().isBlank() || call.id().length() > 100 || !ids.add(call.id())
                        || call.name() == null || call.arguments() == null || call.arguments().length() > 16_000)
                    throw new IllegalStateException("模型返回无效的工具调用");
            }
            // calls 保存历轮调用；batchStart 标记本轮起点，nextToolIndex 指向下一项待处理调用。
            // 保存原助手消息，后续工具响应要与这里的模型 toolCallId 一一配对。
            run.getMessages().add(LoopMessages.store(output));
            run.setBatchStart(run.getCalls().size());
            run.setNextToolIndex(run.getBatchStart());
            for (var requested : output.getToolCalls()) {
                var call = new Call();
                // id 是内部执行记录ID，modelCallId 用于消息配对，operationId 用于业务幂等。
                call.setId(UUID.randomUUID().toString());
                call.setModelCallId(requested.id());
                call.setName(requested.name());
                // 先规范化参数再算摘要，使审核绑定到本次调用的确定参数。
                call.setArguments(policy.normalize(requested.arguments()));
                call.setArgumentsDigest(LoopJson.digest(call.getName() + ":" + call.getArguments()));
                call.setOperationId(UUID.randomUUID().toString());
                run.getCalls().add(call);
            }
            run.setPhase(Phase.PROCESS_TOOL_CALLS);
            store.commit(run); // 完整决策先落盘，随后才可能执行工具。
            return;
        }
        // 没有工具调用只说明模型本轮返回文本；是否完成草稿目标还要看真实工具记录。
        String text = output.getText();
        if (text == null || text.isBlank()) throw new IllegalStateException("模型未返回答案");
        run.getMessages().add(LoopMessages.store(output));
        // 审核拒绝属于已处理的业务结果；SUCCEEDED 表示任务结束，不表示退款或草稿成功。
        if (run.isRefundDenied()) {
            finish(run, AgentStatus.SUCCEEDED, run.getResultType() == null ? "TOOL_DENIED" : run.getResultType(), "本次预退款工具调用未获允许，未生成预退款草稿。");
        } else if (run.getDraftId() != null) {
            // 业务结论以工具记录为准，避免模型将草稿说成已退款。
            finish(run, AgentStatus.SUCCEEDED, "DRAFT_CREATED", "预退款草稿已生成，草稿编号：" + run.getDraftId() + "。尚未提交真实退款申请。");
        } else if (run.isDraftRequested()) {
            // 用户要求草稿但还没有 draftId，保留运行等待补充信息，不采信模型自称已完成。
            run.setStatus(AgentStatus.WAITING_INPUT);
            run.setWaitingUntil(System.currentTimeMillis() + properties.getInputTtlMs());
            run.setAnswer("尚未生成预退款草稿，请补充退款原因或问题说明。\n\n" + text);
            store.commit(run);
        } else finish(run, AgentStatus.SUCCEEDED, "ANSWER", text);
    }

    /**
     * 顺序处理已保存的工具批次，每项先走策略，允许后才调用 ToolExecutor.execute。
     * 例如同批“查课程、生成草稿”：查询成功后游标前移，草稿审核暂停时保持当前游标。
     * 审核决定后 resume 再进入本方法，继续原调用；整批结束后才补工具消息并请求模型。
     */
    private void processTools(AgentRun run) {
        while (run.getNextToolIndex() < run.getCalls().size() && run.getStatus() == AgentStatus.RUNNING) {
            guard(run);
            Call call = run.getCalls().get(run.getNextToolIndex());
            // 已有确定结果的调用直接跳过，恢复时不重复执行。
            if (call.getStatus() == ToolStatus.SUCCEEDED || call.getStatus() == ToolStatus.DENIED) {
                run.setNextToolIndex(run.getNextToolIndex() + 1);
                store.commit(run);
                continue;
            }
            // 可能上一次已经成功创建草稿，但尚未来得及保存工具结果。
            if (call.getName().equals("prepareRefund") && call.getStatus() == ToolStatus.EXECUTING) {
                String existing = store.draft(call.getOperationId());
                if (existing != null) { succeeded(run, call, existing); continue; }
            }
            // 仅从当前 Agent 的允许列表解析工具，模型编造的工具名不能走全局回退。
            var registered = registry.resolve(run, call.getName());
            var latest = run.getOrder();
            // 审核等待可能很久，执行草稿前重新读取订单依据，再与审核快照比较。
            if (registered != null && call.getName().equals("prepareRefund"))
                latest = timed(run, () -> business.context(run.getUserId(), run.getOrder().getOrderDetailId()), properties.getToolTimeoutMs());
            var verdict = policy.evaluate(run, call, registered, latest);
            if (verdict.decision() == ToolExecutePolicy.Decision.REQUIRE_APPROVAL) {
                // 首次申请或旧批准已不适用：冻结当前参数摘要、订单依据和有效期，创建具体调用的审核单。
                if (call.getApprovalId() != null) {
                    run.getApprovals().stream().filter(a -> a.getId().equals(call.getApprovalId())).forEach(a -> {
                        a.setStatus(ApprovalStatus.INVALIDATED);
                        a.setVersion(a.getVersion() + 1);
                    });
                }
                var approval = new Approval();
                approval.setId(UUID.randomUUID().toString());
                approval.setCallId(call.getId());
                approval.setArgumentsDigest(call.getArgumentsDigest());
                approval.setOrder(latest);
                approval.setExpiresAt(System.currentTimeMillis() + properties.getApprovalTtlMs());
                run.getApprovals().add(approval);
                call.setApprovalId(approval.getId());
                call.setStatus(ToolStatus.WAITING_APPROVAL);
                run.setOrder(latest);
                run.setStatus(AgentStatus.WAITING_APPROVAL);
                run.setWaitingUntil(approval.getExpiresAt());
                run.setAnswer("预退款草稿生成请求正在等待管理员或客服审核。");
                // 审核单、工具状态、运行快照原子提交。保持 phase 和游标，退出后由 finally 释放租约。
                store.commit(run);
                return;
            }
            if (verdict.decision() == ToolExecutePolicy.Decision.DENY) {
                // 拒绝也生成对应工具结果，后续模型才能看到调用被拒绝；禁止本运行再次申请退款动作。
                call.setStatus(ToolStatus.DENIED);
                call.setResult(json.write(Map.of("status", "DENIED", "reason", Objects.toString(verdict.reason(), "不允许执行"))));
                if (call.getName().equals("prepareRefund") && run.getDraftId() == null && !run.isRefundDenied()) {
                    run.setRefundDenied(true);
                    boolean rejected = run.getApprovals().stream().anyMatch(a -> a.getId().equals(call.getApprovalId()) && a.getStatus() == ApprovalStatus.REJECTED);
                    run.setResultType(rejected ? "APPROVAL_REJECTED" : "TOOL_DENIED");
                }
                run.setNextToolIndex(run.getNextToolIndex() + 1);
                store.commit(run);
                continue;
            }
            if (run.getToolCalls() >= properties.getMaxToolCalls()) {
                finish(run, AgentStatus.EXPIRED, "LIMIT_REACHED", "工具执行次数已达到上限");
                return;
            }
            // 执行前先保存意图和预算；operationId 已在模型响应落库时确定，恢复时继续使用。
            call.setStatus(ToolStatus.EXECUTING);
            run.setToolCalls(run.getToolCalls() + 1);
            store.commit(run);
            try {
                String result = timed(run, () -> executor.execute(run, call, registered), properties.getToolTimeoutMs());
                succeeded(run, call, result);
            } catch (Exception error) {
                if (call.getName().equals("prepareRefund")) {
                    String existing = store.draft(call.getOperationId());
                    if (existing != null) { succeeded(run, call, existing); continue; }
                    // 超时/异常不代表副作用一定没发生；找不到草稿时交给人工核对后显式恢复。
                    call.setStatus(ToolStatus.UNKNOWN);
                    run.setStatus(AgentStatus.RECOVERY_REQUIRED);
                    run.setError("草稿调用结果需核对；管理员可核对后恢复同一操作");
                    store.commit(run);
                    log.warn("草稿工具结果待核对, runId={}", run.getId(), error);
                    return;
                }
                call.setStatus(ToolStatus.FAILED);
                call.setResult(json.write(Map.of("status", "ERROR", "reason", "课程查询失败，请稍后重试")));
                store.commit(run);
                throw error;
            }
        }
        if (run.getStatus() == AgentStatus.RUNNING) {
            // 本批所有调用都有结果后，按原 modelCallId 一次性补齐 ToolResponseMessage。
            // 等待审核时不会走到这里，避免带着缺失工具响应的消息再次请求模型。
            var reply = LoopMessages.text("TOOL", "");
            reply.setReplies(run.getCalls().subList(run.getBatchStart(), run.getCalls().size()).stream()
                    .map(c -> new ToolReply(c.getModelCallId(), c.getName(), c.getResult())).toList());
            run.getMessages().add(reply);
            run.setPhase(Phase.CALL_MODEL);
            store.commit(run);
        }
    }

    /** 将工具结果、业务完成标记和游标推进一起提交；随后处理下一工具或结束本批。 */
    @SuppressWarnings("unchecked")
    private void succeeded(AgentRun run, Call call, String result) {
        call.setStatus(ToolStatus.SUCCEEDED);
        call.setResult(result);
        if (call.getName().equals("queryCourseById")) run.setCourseQueried(true);
        if (call.getName().equals("prepareRefund")) {
            run.setDraftId(call.getOperationId());
            run.setDraft(json.read(result, Map.class));
        }
        run.setNextToolIndex(run.getNextToolIndex() + 1);
        store.commit(run);
    }

    /** 每轮推进前核对执行权，阻止已被取消、外部修改或租约过期的旧工作者继续推进。 */
    private void guard(AgentRun run) {
        var current = store.get(run.getId());
        if (current.getStatus() != AgentStatus.RUNNING || current.getVersion() != run.getVersion()
                || current.getLeaseToken() != run.getLeaseToken() || current.getLeaseUntil() <= System.currentTimeMillis())
            throw new LoopException(409, "运行已变化或租约失效");
    }

    /**
     * 将阻塞调用放到 boundedElastic 执行，并限制单次等待及剩余执行预算。
     * activeMs 累计本方法包裹的调用耗时，不包含人工审核等待；超时不保证底层远程操作撤销。
     */
    private <T> T timed(AgentRun run, Callable<T> action, long timeoutMs) {
        long started = System.nanoTime();
        long remaining = properties.getActiveBudgetMs() - run.getActiveMs();
        if (remaining <= 0) throw new LoopException(408, "运行预算已耗尽");
        try {
            return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic())
                    .timeout(Duration.ofMillis(Math.min(timeoutMs, remaining))).block();
        } finally { run.setActiveMs(run.getActiveMs() + (System.nanoTime() - started) / 1_000_000); }
    }

    /** 保存终态、结果类型和对外回答，phase 标为 FINALIZE 后不再进入下一轮循环。 */
    private void finish(AgentRun run, AgentStatus status, String type, String answer) {
        run.setStatus(status);
        run.setResultType(type);
        run.setAnswer(answer);
        run.setPhase(Phase.FINALIZE);
        store.commit(run);
    }
}
