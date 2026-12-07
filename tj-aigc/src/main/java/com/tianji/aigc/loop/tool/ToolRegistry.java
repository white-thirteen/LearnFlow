package com.tianji.aigc.loop.tool;

import com.tianji.aigc.enums.AgentTypeEnum;
import com.tianji.aigc.loop.domain.AgentRun;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.LinkedHashMap;
import java.util.Map;

public class ToolRegistry {
    public enum ExecutionMode { AUTO, REQUIRE_APPROVAL }
    public record RegisteredTool(ToolCallback callback, ExecutionMode executionMode, String version) { }
    private final Map<String, RegisteredTool> refundTools = new LinkedHashMap<>();

    /** 启动时将 RefundTools 的 @Tool 方法转换为回调，并为每个工具绑定后端执行策略。 */
    public ToolRegistry(RefundTools tools) {
        for (var callback : ToolCallbacks.from(tools)) {
            String name = callback.getToolDefinition().name();
            ExecutionMode mode = switch (name) {
                case "queryCourseById" -> ExecutionMode.AUTO;
                case "prepareRefund" -> ExecutionMode.REQUIRE_APPROVAL;
                default -> throw new IllegalStateException("未声明退款工具策略: " + name);
            };
            if (refundTools.putIfAbsent(name, new RegisteredTool(callback, mode, "v1")) != null)
                throw new IllegalStateException("工具名称重复: " + name);
        }
        if (refundTools.size() != 2) throw new IllegalStateException("退款 Agent 必须恰好注册两个工具");
    }

    /** 模型请求阶段：提供当前 Agent 的工具定义，让模型了解名称、描述和参数 Schema。 */
    public ToolCallback[] callbacks(AgentTypeEnum type) {
        return type == AgentTypeEnum.REFUND ? refundTools.values().stream().map(RegisteredTool::callback).toArray(ToolCallback[]::new) : new ToolCallback[0];
    }

    /** 执行阶段：只解析当前 Agent 获准的工具，返回 null 时由策略拒绝未知工具。 */
    public RegisteredTool resolve(AgentRun run, String name) {
        return "REFUND".equals(run.getAgentType()) ? refundTools.get(name) : null;
    }
}
