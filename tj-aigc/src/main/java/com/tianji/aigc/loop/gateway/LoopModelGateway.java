package com.tianji.aigc.loop.gateway;

import com.tianji.aigc.enums.AgentTypeEnum;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.support.LoopJson;
import com.tianji.aigc.loop.support.LoopMessages;
import com.tianji.aigc.loop.tool.ToolRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.Arrays;

@RequiredArgsConstructor
public class LoopModelGateway {
    private final ChatModel model;
    private final ToolRegistry tools;
    private final LoopJson json;

    /** 对默认模型选项计算摘要，供运行启动和后续模型调用检查配置是否变化。 */
    public String version() { return LoopJson.digest(json.write(model.getDefaultOptions())); }

    /**
     * 将持久化上下文恢复成 Prompt，调用模型取得完整回答或工具请求。
     * 调用者是 AgentLoopRunner.callModel；本方法不执行模型提出的工具调用。
     */
    public ChatResponse call(AgentRun run) {
        if (!version().equals(run.getModelVersion())) throw new LoopException(409, "模型配置已变化，不能静默恢复旧运行");
        // 修改本次请求的选项副本，避免改变其他 Agent 共用的默认模型配置。
        var options = model.getDefaultOptions().copy();
        if (!(options instanceof ToolCallingChatOptions calling)) throw new IllegalStateException("模型不支持工具调用选项");
        if ((calling.getToolCallbacks() != null && !calling.getToolCallbacks().isEmpty())
                || (calling.getToolNames() != null && !calling.getToolNames().isEmpty()))
            throw new IllegalStateException("退款模型不能配置全局默认工具，应通过当前Agent注册器挂载");
        // 关键开关：把执行权交回运行器，确保每项工具都经过策略校验、审核和 checkpoint。
        calling.setInternalToolExecutionEnabled(false);
        calling.setToolNames(java.util.Set.of());
        calling.setToolCallbacks(Arrays.asList(tools.callbacks(AgentTypeEnum.REFUND)));
        // 运行身份和 operationId 稍后由 ToolExecutor 注入，模型只需要工具定义。
        calling.setToolContext(java.util.Map.of());
        return model.call(new Prompt(LoopMessages.restore(run), calling));
    }
}
