package com.tianji.aigc.agent;

import com.tianji.aigc.dto.ChatDTO;
import com.tianji.aigc.enums.AgentTypeEnum;
import com.tianji.aigc.enums.ChatEventTypeEnum;
import com.tianji.aigc.loop.dto.StartRefundRunCommand;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.service.LoopFacade;
import com.tianji.aigc.vo.ChatEventVO;
import com.tianji.common.utils.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.UUID;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "tj.ai.loop", name = "enabled", havingValue = "true")
public class RefundAgent implements Agent {
    private final LoopFacade loops;

    @Override public AgentTypeEnum getAgentType() { return AgentTypeEnum.REFUND; }

    @Override public String process(String question, String sessionId) {
        throw new LoopException(400, "退款任务可能等待人工审核，请使用运行或流式入口");
    }

    @Override public Flux<ChatEventVO> processStream(String question, String sessionId) {
        return processStream(new ChatDTO(question, sessionId));
    }

    /**
     * 聊天路由选中 REFUND 后的适配入口，与独立运行接口汇合到 LoopFacade.start。
     * 返回 runId 和当前状态后结束本次流连接，后续由前端轮询运行接口。
     */
    public Flux<ChatEventVO> processStream(ChatDTO request) {
        var run = loops.start(new StartRefundRunCommand(request.getSessionId(),
                request.getClientRequestId() == null ? UUID.randomUUID().toString() : request.getClientRequestId(),
                request.getOrderDetailId(), request.getQuestion(), !Boolean.FALSE.equals(request.getDraftRequested())));
        // STOP 只结束这次聊天连接，不代表后台任务完成，也不会取消等待审核的任务。
        return Flux.just(ChatEventVO.builder().eventType(ChatEventTypeEnum.RUN_STATUS.getValue()).eventData(run).build(), AbstractAgent.STOP_EVENT);
    }

    @Override public void stop(String sessionId) { loops.cancelSession(UserContext.getUser(), sessionId); }
}
