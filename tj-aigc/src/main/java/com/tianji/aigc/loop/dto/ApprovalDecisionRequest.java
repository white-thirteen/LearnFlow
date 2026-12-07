package com.tianji.aigc.loop.dto;

import com.tianji.aigc.loop.enums.ApprovalDecision;
import jakarta.validation.constraints.*;

public record ApprovalDecisionRequest(@NotNull ApprovalDecision decision,
                                      @NotNull @Positive Long expectedVersion,
                                      @Size(max = 1000) String comment) { }
