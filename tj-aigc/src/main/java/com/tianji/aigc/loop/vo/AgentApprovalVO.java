package com.tianji.aigc.loop.vo;

import com.tianji.aigc.loop.domain.AgentRun.ApprovalStatus;
import com.tianji.api.dto.trade.RefundContextDTO;

public record AgentApprovalVO(String id, String runId, Long userId, String toolName, String arguments,
                              RefundContextDTO order, ApprovalStatus status, long version,
                              long expiresAt, Long reviewerId, String comment) { }
