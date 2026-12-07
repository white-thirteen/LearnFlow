package com.tianji.aigc.loop.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.Set;

@Data
@ConfigurationProperties("tj.ai.loop")
public class LoopProperties {
    private boolean enabled;
    private int maxModelCalls = 6;
    private int maxToolCalls = 10;
    private long modelTimeoutMs = 30_000;
    private long toolTimeoutMs = 15_000;
    private long activeBudgetMs = 120_000;
    private long approvalTtlMs = 86_400_000;
    private long inputTtlMs = 86_400_000;
    private long leaseMs = 90_000;
    private Set<Long> reviewerRoleIds = new HashSet<>();
}
