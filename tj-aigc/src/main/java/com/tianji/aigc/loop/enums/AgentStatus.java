package com.tianji.aigc.loop.enums;

public enum AgentStatus {
    CREATED, RUNNING, WAITING_INPUT, WAITING_APPROVAL,
    SUCCEEDED, FAILED, CANCELLED, EXPIRED, RECOVERY_REQUIRED;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == EXPIRED;
    }
}
