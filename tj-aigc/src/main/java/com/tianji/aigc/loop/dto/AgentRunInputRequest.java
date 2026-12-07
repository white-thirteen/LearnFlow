package com.tianji.aigc.loop.dto;

import jakarta.validation.constraints.*;

public record AgentRunInputRequest(@NotNull @Positive Long expectedVersion,
                                   @Positive Long orderDetailId,
                                   @NotBlank @Size(max = 4000) String question) { }
