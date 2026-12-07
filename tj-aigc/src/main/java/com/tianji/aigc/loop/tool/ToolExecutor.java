package com.tianji.aigc.loop.tool;

import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.common.utils.UserContext;
import org.springframework.ai.chat.model.ToolContext;

import java.util.Map;

public class ToolExecutor {
    /**
     * 逐项执行已通过策略的工具，调用链为 processTools → execute → RefundTools 对应方法。
     * ToolCallback 完成 JSON 参数绑定，ToolContext 额外携带服务端可信运行信息。
     */
    public String execute(AgentRun run, AgentRun.Call call, ToolRegistry.RegisteredTool tool) {
        // 后台线程不依赖原 HTTP 线程的登录上下文，按持久化的发起人身份建立工具调用上下文。
        Long previous = UserContext.getUser();
        UserContext.setUser(run.getUserId());
        try {
            return tool.callback().call(call.getArguments(), new ToolContext(Map.of("run", run, "call", call,
                    "userId", run.getUserId(), "requestId", run.getId(), "operationId", call.getOperationId())));
        } finally {
            // 线程池会复用线程，必须还原身份，避免后续任务继承本次用户。
            if (previous == null) UserContext.removeUser(); else UserContext.setUser(previous);
        }
    }
}
