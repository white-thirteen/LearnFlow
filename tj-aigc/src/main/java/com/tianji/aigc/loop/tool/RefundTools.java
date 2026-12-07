package com.tianji.aigc.loop.tool;

import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.gateway.RefundBusinessGateway;
import com.tianji.aigc.loop.repository.CheckpointStore;
import com.tianji.aigc.loop.support.LoopJson;
import com.tianji.aigc.tools.result.CourseInfo;
import com.tianji.api.client.course.CourseClient;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.Objects;

@RequiredArgsConstructor
public class RefundTools {
    private final CourseClient courses;
    private final RefundBusinessGateway business;
    private final CheckpointStore store;
    private final LoopJson json;

    /** 通过课程服务取得真实课程信息；成功结果由运行器保存，并设置 courseQueried 前置标记。 */
    @Tool(description = "查询本次退款订单对应课程的真实详细信息。生成预退款草稿前必须先成功调用此工具。")
    public CourseInfo queryCourseById(@ToolParam(description = "本次订单对应的课程ID") Long courseId) {
        var result = CourseInfo.of(courses.baseInfo(courseId, true));
        if (result == null || !Objects.equals(result.getId(), courseId)) throw new LoopException(502, "未查询到对应课程");
        return result;
    }

    /**
     * 在获得人工批准后创建本地预退款草稿，不提交真实退款申请或调用支付接口。
     * 调用前运行器已保存 EXECUTING；本方法按 operationId 幂等写草稿，返回后再由 succeeded 保存进度。
     */
    @Tool(description = "生成预退款草稿，不提交真实退款。必须先查课程，随后由管理员或客服批准本次调用才能执行。金额由服务端依据订单实付金额计算。")
    @SuppressWarnings("unchecked")
    public java.util.Map<String, Object> prepareRefund(@ToolParam(description = "订单明细ID") Long orderDetailId,
                                @ToolParam(description = "退款原因") String refundReason,
                                @ToolParam(description = "问题说明") String questionDesc,
                                ToolContext context) {
        // run/call 由 ToolExecutor 注入，不是模型可填写的工具参数，用户身份和幂等ID取自这里。
        var run = (AgentRun) context.getContext().get("run");
        var call = (AgentRun.Call) context.getContext().get("call");
        // 幂等查找优先于最新业务校验，执行成功后发生重启仍可取回原结果。
        String existing = store.draft(call.getOperationId());
        if (existing != null) return json.read(existing, java.util.Map.class);
        var approval = run.getApprovals().stream().filter(a -> a.getId().equals(call.getApprovalId())).findFirst().orElseThrow();
        if (approval.getStatus() != AgentRun.ApprovalStatus.APPROVED
                || approval.getExpiresAt() <= System.currentTimeMillis()
                || !Objects.equals(approval.getArgumentsDigest(), call.getArgumentsDigest())) throw new LoopException(409, "本次工具调用未获有效批准");
        // 策略判定到实际执行之间仍有时间窗口，因此创建前再次确认最新资格和审核依据。
        var latest = business.context(run.getUserId(), orderDetailId);
        if (!latest.isEligible() || !Objects.equals(json.write(latest), json.write(approval.getOrder())))
            throw new LoopException(409, "订单依据已变化，需重新审核");
        // 当前实验草稿按订单实付金额预估，金额单位为分；不使用课程标价或模型计算的金额。
        var draft = new LinkedHashMap<String, Object>();
        draft.put("draftId", call.getOperationId());
        draft.put("status", "DRAFT");
        draft.put("orderDetailId", orderDetailId);
        draft.put("courseId", latest.getCourseId());
        draft.put("courseName", latest.getCourseName());
        draft.put("paidAmountFen", latest.getPaidAmountFen());
        draft.put("proposedRefundAmountFen", latest.getPaidAmountFen());
        draft.put("rule", "实验草稿按订单实付金额预估，未提交真实退款");
        draft.put("refundReason", refundReason);
        draft.put("questionDesc", questionDesc);
        return json.read(store.createDraft(run, call, json.write(draft)), java.util.Map.class);
    }
}
