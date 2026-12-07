package com.tianji.aigc.loop.vo;

import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.enums.AgentStatus;

import java.util.Map;

public record AgentRunVO(String runId, String sessionId, AgentStatus status, AgentRun.Phase phase,
                         long version, String answer, String resultType, String draftId, String error,
                         String approvalId, Long orderDetailId, int modelCalls, int toolCalls,
                         long updatedAt, Map<String, Object> draft) { }
