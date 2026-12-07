package com.tianji.aigc.loop.dto;

public record StartRefundRunCommand(String sessionId, String clientRequestId, Long orderDetailId,
                                    String question, boolean draftRequested) { }
