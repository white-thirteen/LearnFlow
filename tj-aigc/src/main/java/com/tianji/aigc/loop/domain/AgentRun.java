package com.tianji.aigc.loop.domain;

import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.api.dto.trade.RefundContextDTO;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次运行的可持久化数据快照，不包含 Bean、线程或登录 Token。
 * status 决定能否继续执行，phase 决定执行入口，nextToolIndex 决定待处理的工具位置。
 * 例如 WAITING_APPROVAL + PROCESS_TOOL_CALLS + 游标1，表示暂停在第2项工具调用前。
 */
@Data
public class AgentRun {
    public enum Phase { CALL_MODEL, PROCESS_TOOL_CALLS, FINALIZE }
    public enum ToolStatus { PENDING, WAITING_APPROVAL, APPROVED, EXECUTING, SUCCEEDED, DENIED, FAILED, UNKNOWN }
    public enum ApprovalStatus { PENDING, APPROVED, REJECTED, EXPIRED, INVALIDATED }

    private int schemaVersion = 1;
    private String id;
    private Long userId;
    private String sessionId;
    private String clientRequestId;
    private String requestDigest;
    private String agentType = "REFUND";
    private AgentStatus status = AgentStatus.CREATED;
    private Phase phase = Phase.CALL_MODEL;
    private String prompt;
    private String modelVersion;
    private String toolsVersion = "refund-tools-v1";
    private String policyVersion = "refund-policy-v1";
    // 提供给模型的完整消息协议，包含助手工具请求及其对应的工具响应。
    private List<StoredMessage> messages = new ArrayList<>();
    private List<String> userInputs = new ArrayList<>();
    // 累积保存历轮工具调用；每次模型返回新批次时，batchStart 记录其在列表中的起点。
    private List<Call> calls = new ArrayList<>();
    private List<Approval> approvals = new ArrayList<>();
    // 指向下一项待处理调用：成功/拒绝后前移，等待审核时保持，恢复时从原位置继续。
    private int nextToolIndex;
    private int batchStart;
    private int modelCalls;
    private int toolCalls;
    private long activeMs;
    private long createdAt;
    private long updatedAt;
    private long waitingUntil;
    // version 防止旧快照覆盖新进度，leaseToken 防止旧工作者在执行权变化后继续写入。
    private long version;
    private long leaseToken;
    private long leaseUntil;
    private String leaseOwner;
    private RefundContextDTO order;
    private boolean courseQueried;
    private boolean refundDenied;
    private boolean draftRequested = true;
    private String draftId;
    private java.util.Map<String, Object> draft;
    private String resultType;
    private String answer;
    private String error;

    @Data
    public static class StoredMessage {
        private String role;
        private String text;
        private List<ModelToolCall> toolCalls = new ArrayList<>();
        private List<ToolReply> replies = new ArrayList<>();
    }

    public record ModelToolCall(String id, String name, String arguments) { }
    public record ToolReply(String id, String name, String data) { }

    /** 单项调用的执行记录，与模型消息中的原始工具调用关联，同时持有业务幂等信息。 */
    @Data
    public static class Call {
        private String id;
        // 模型返回的 toolCallId，构造 ToolResponseMessage 时必须用它配对。
        private String modelCallId;
        private String name;
        private String arguments;
        private String argumentsDigest;
        // 执行前生成并落库的业务操作ID；重启和显式恢复时保持不变，用于找回同一草稿。
        private String operationId;
        private ToolStatus status = ToolStatus.PENDING;
        private String result;
        private String approvalId;
    }

    /** 绑定到一个 Call 及其参数摘要、订单依据的审核快照，不是对工具的永久授权。 */
    @Data
    public static class Approval {
        private String id;
        private String callId;
        private String argumentsDigest;
        private RefundContextDTO order;
        private ApprovalStatus status = ApprovalStatus.PENDING;
        private long version = 1;
        private long expiresAt;
        private Long reviewerId;
        private String comment;
        private long decidedAt;
    }
}
