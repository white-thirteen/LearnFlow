package com.tianji.aigc.loop.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.support.LoopJson;
import com.tianji.api.dto.trade.RefundContextDTO;
import lombok.RequiredArgsConstructor;

import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import static com.tianji.aigc.loop.domain.AgentRun.*;

@RequiredArgsConstructor
public class ToolExecutePolicy {
    public enum Decision { ALLOW, REQUIRE_APPROVAL, DENY }
    public record Verdict(Decision decision, String reason) { }
    private final ObjectMapper mapper;
    private final LoopJson json;

    /**
     * 对单项工具调用作纯判定，不写运行状态、不调用远程服务；调用方是 processTools。
     * ALLOW 才能执行，REQUIRE_APPROVAL 交给运行器保存审核并暂停，DENY 生成拒绝结果。
     * latest 是运行器刚查询的订单依据，用于判断原批准是否仍适用。
     */
    public Verdict evaluate(AgentRun run, Call call, ToolRegistry.RegisteredTool tool, RefundContextDTO latest) {
        if (tool == null) return deny("该 Agent 未获授权使用此工具");
        if (run.getOrder() == null) return deny("缺少订单上下文");
        JsonNode args;
        try { args = mapper.readTree(call.getArguments()); }
        catch (Exception e) { return deny("工具参数不是有效JSON"); }
        if (args == null || !args.isObject()) return deny("工具参数必须是JSON对象");
        // 参数白名单排除模型自行添加的 userId、approved 等字段，身份和批准以服务端记录为准。
        Set<String> allowed = call.getName().equals("queryCourseById") ? Set.of("courseId") : Set.of("orderDetailId", "refundReason", "questionDesc");
        var fields = args.fieldNames();
        while (fields.hasNext()) if (!allowed.contains(fields.next())) return deny("工具包含未声明参数");
        // AUTO 仍需确认课程归属和策略配置，自动执行不表示跳过业务校验。
        if (call.getName().equals("queryCourseById")) {
            if (!idMatches(args.get("courseId"), run.getOrder().getCourseId())) return deny("课程ID与退款订单不一致");
            if (tool.executionMode() != ToolRegistry.ExecutionMode.AUTO) return deny("课程查询工具执行策略配置错误");
            return new Verdict(Decision.ALLOW, null);
        }
        if (tool.executionMode() != ToolRegistry.ExecutionMode.REQUIRE_APPROVAL) return deny("预退款工具必须配置人工审核策略");
        if (run.isRefundDenied()) return deny("本次运行已拒绝预退款，不能重复申请");
        if (run.getDraftId() != null) return deny("本次运行已生成草稿");
        // 前置查询由真实成功记录驱动，不能只依赖提示词要求模型遵守调用顺序。
        if (!run.isCourseQueried()) return deny("请先查询订单对应课程");
        if (!idMatches(args.get("orderDetailId"), run.getOrder().getOrderDetailId())) return deny("订单明细不一致");
        if (!text(args.get("refundReason"), 200) || !text(args.get("questionDesc"), 2000)) return deny("退款原因或问题说明缺失或过长");
        if (latest == null || !latest.isEligible()) return deny(latest == null ? "缺少最新订单依据" : latest.getReason());
        if (!Objects.equals(latest.getUserId(), run.getUserId()) || !Objects.equals(latest.getCourseId(), run.getOrder().getCourseId())) return deny("订单归属或课程已变化");
        // 批准绑定当前参数摘要及订单快照；拒绝不能重试绕过，过期或依据变化则不能复用批准。
        if (call.getApprovalId() != null) {
            var approval = run.getApprovals().stream().filter(a -> a.getId().equals(call.getApprovalId())).findFirst().orElse(null);
            if (approval != null && approval.getStatus() == ApprovalStatus.REJECTED) return deny("管理员拒绝了本次工具调用");
            if (approval != null && approval.getStatus() == ApprovalStatus.APPROVED
                    && approval.getExpiresAt() > System.currentTimeMillis()
                    && Objects.equals(approval.getArgumentsDigest(), call.getArgumentsDigest())
                    && Objects.equals(json.write(latest), json.write(approval.getOrder()))) return new Verdict(Decision.ALLOW, null);
        }
        // 未获得适用批准时交回运行器创建审核单；本方法不直接修改状态或持久化。
        return new Verdict(Decision.REQUIRE_APPROVAL, "生成预退款草稿需要管理员或客服审核");
    }

    /** 按顶层参数名排序生成稳定 JSON，供调用参数摘要使用；非法参数留给 evaluate 明确拒绝。 */
    public String normalize(String arguments) {
        try {
            JsonNode root = mapper.readTree(arguments);
            if (root == null || !root.isObject()) return arguments;
            var sorted = new TreeMap<String, JsonNode>();
            root.fields().forEachRemaining(e -> sorted.put(e.getKey(), e.getValue()));
            return json.write(sorted);
        } catch (Exception e) { return arguments; }
    }

    private boolean idMatches(JsonNode node, Long expected) {
        return node != null && node.isIntegralNumber() && node.canConvertToLong() && Objects.equals(node.longValue(), expected);
    }
    private boolean text(JsonNode node, int max) { return node != null && node.isTextual() && !node.asText().isBlank() && node.asText().length() <= max; }
    private Verdict deny(String reason) { return new Verdict(Decision.DENY, reason); }
}
