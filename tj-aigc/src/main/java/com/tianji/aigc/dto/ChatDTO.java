package com.tianji.aigc.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatDTO {

    /**
     * 用户的问题
     */
    private String question;
    /**
     * 会话id
     */
    private String sessionId;
    private Long orderDetailId;
    private String clientRequestId;
    private Boolean draftRequested;

    public ChatDTO(String question, String sessionId) {
        this.question = question;
        this.sessionId = sessionId;
    }
}
