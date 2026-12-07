package com.tianji.aigc.loop.dto;

import jakarta.validation.constraints.*;

public record StartRefundRunRequest(@NotBlank @Size(max = 64) String sessionId,
                                    @NotBlank @Size(max = 100) String clientRequestId,
                                    @Positive Long orderDetailId,
                                    @NotBlank @Size(max = 4000) String question,
                                    Boolean draftRequested) { }
