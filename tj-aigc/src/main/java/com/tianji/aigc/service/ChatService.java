package com.tianji.aigc.service;

import com.tianji.aigc.vo.ChatEventVO;
import com.tianji.common.utils.UserContext;
import reactor.core.publisher.Flux;

public interface ChatService {
    default Flux<ChatEventVO> chat(com.tianji.aigc.dto.ChatDTO request) {
        return chat(request.getQuestion(), request.getSessionId());
    }

    /**
     * 获取对话id，规则：用户id_会话id
     *
     * @param sessionId 会话id
     * @return 对话id
     */
    static String getConversationId(String sessionId) {
        return UserContext.getUser() + "_" + sessionId;
    }

    Flux<ChatEventVO> chat(String question, String sessionId);

    void stop(String sessionId);


}
