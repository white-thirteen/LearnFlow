package com.tianji.aigc.loop.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record AgentRunRecoverRequest(@NotNull @Positive Long expectedVersion) { }
