package com.tianji.promotion.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "tj.promotion.relay")
public class CouponRelayProperties {
    /**
     * 是否开启优惠券 Stream Relay 任务
     */
    private boolean enabled = true;

    /**
     * 单次 XREADGROUP / 巡检拉取批量大小
     */
    private int batchSize = 50;

    /**
     * XREADGROUP 阻塞超时时间（毫秒）
     */
    private long blockMillis = 2000L;

    /**
     * Pending 消息超过该空闲时间后允许重新认领（毫秒）
     */
    private long claimIdleMillis = 30000L;

    /**
     * PEL 巡检间隔（毫秒）
     */
    private long claimIntervalMillis = 10000L;

    /**
     * 最大重试投递次数（超过后转入死信 Stream 并告警）
     */
    private long maxRetry = 5L;

    /**
     * RabbitMQ Publisher Confirm 等待超时时间（毫秒）
     */
    private long confirmTimeoutMillis = 3000L;

    /**
     * Stream 安全修剪间隔（毫秒）
     */
    private long trimIntervalMillis = 60000L;

    /**
     * 无 Pending 消息时 Stream 近似保留的最大长度
     */
    private long streamMaxLen = 100000L;
}
