package com.tianji.aigc.agent;

import com.tianji.aigc.config.SystemPromptConfig;
import com.tianji.aigc.enums.AgentTypeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

/**
 * 路由智能体
 */
@Component
@RequiredArgsConstructor
public class RouteAgent extends AbstractAgent {

    private final SystemPromptConfig systemPromptConfig;
    @Value("${tj.ai.loop.enabled:false}")
    private boolean loopEnabled;

    @Override
    public String systemMessage() {
        String prompt = this.systemPromptConfig.getRouteAgentSystemMessage().get();
        return loopEnabled ? prompt + "\n新增分类REFUND：课程退款、预退款或退款草稿诉求返回REFUND；仅分类，不执行退款。" : prompt;
    }

    @Override
    public AgentTypeEnum getAgentType() {
        return AgentTypeEnum.ROUTE;
    }

    /**
     * 路由智能体不写会话记忆，避免把分类结果（RECOMMEND/BUY...）和用户问题写进历史；
     * 需要上下文时由 AbstractAgent 以只读方式注入最近几条历史。
     */
    @Override
    protected boolean memoryEnabled() {
        return false;
    }

}
