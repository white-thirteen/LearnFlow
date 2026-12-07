package com.tianji.promotion.relay;

import com.tianji.common.autoconfigure.mq.BasicIdMessageProcessor;
import com.tianji.common.constants.MqConstants;
import com.tianji.common.utils.CollUtils;
import com.tianji.common.utils.NumberUtils;
import com.tianji.promotion.config.CouponRelayProperties;
import com.tianji.promotion.constants.PromotionConstants;
import com.tianji.promotion.domain.dto.UserCouponDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_DLQ_STREAM_KEY;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_GROUP;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_STREAM_KEY;

/**
 * 优惠券 Redis Stream -> RabbitMQ 可靠中继任务
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CouponStreamRelay implements SmartLifecycle {

    private final StringRedisTemplate redisTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final CouponRelayProperties properties;

    private final MessagePostProcessor idMessageProcessor = new BasicIdMessageProcessor();
    private final String consumerName = "relay-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ExecutorService pollerExecutor;
    private ScheduledExecutorService maintenanceExecutor;

    @Override
    public void start() {
        if (!properties.isEnabled()) {
            log.info("CouponStreamRelay 已禁用，跳过启动");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        initConsumerGroup();

        pollerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "coupon-stream-relay-poller");
            t.setDaemon(false);
            return t;
        });
        pollerExecutor.submit(this::runPollLoop);

        maintenanceExecutor = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "coupon-stream-relay-maintenance");
            t.setDaemon(false);
            return t;
        });
        maintenanceExecutor.scheduleWithFixedDelay(
                this::safeReclaimPending,
                properties.getClaimIntervalMillis(),
                properties.getClaimIntervalMillis(),
                TimeUnit.MILLISECONDS
        );
        maintenanceExecutor.scheduleWithFixedDelay(
                this::safeTrimStream,
                properties.getTrimIntervalMillis(),
                properties.getTrimIntervalMillis(),
                TimeUnit.MILLISECONDS
        );
        log.info("CouponStreamRelay 启动完成，consumer={}", consumerName);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("正在优雅停止 CouponStreamRelay，consumer={}", consumerName);
        if (maintenanceExecutor != null) {
            maintenanceExecutor.shutdown();
        }
        if (pollerExecutor != null) {
            pollerExecutor.shutdown();
        }
        awaitTermination(maintenanceExecutor, "maintenanceExecutor");
        awaitTermination(pollerExecutor, "pollerExecutor");
        log.info("CouponStreamRelay 已停止，consumer={}", consumerName);
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // 先于数据源和连接工厂关闭，确保停机时还能完成当前批次 Confirm 和 XACK
        return Integer.MAX_VALUE - 1000;
    }

    /**
     * 初始化消费组（若 Stream 不存在则 MKSTREAM 自动创建）
     */
    public void initConsumerGroup() {
        try {
            redisTemplate.execute((RedisCallback<Object>) connection -> {
                connection.execute(
                        "XGROUP",
                        "CREATE".getBytes(StandardCharsets.UTF_8),
                        COUPON_EVENT_STREAM_KEY.getBytes(StandardCharsets.UTF_8),
                        COUPON_EVENT_GROUP.getBytes(StandardCharsets.UTF_8),
                        "0".getBytes(StandardCharsets.UTF_8),
                        "MKSTREAM".getBytes(StandardCharsets.UTF_8)
                );
                return null;
            });
            log.info("初始化 Redis Stream 消费组成功: stream={}, group={}", COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP);
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("BUSYGROUP")) {
                log.debug("Redis Stream 消费组已存在: stream={}, group={}", COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP);
            } else {
                log.warn("初始化 Redis Stream 消费组异常: {}", e.getMessage(), e);
            }
        }
    }

    private void runPollLoop() {
        while (running.get()) {
            try {
                pollAndRelayOnce();
            } catch (Exception e) {
                if (running.get()) {
                    log.error("CouponStreamRelay 拉取循环异常", e);
                    sleepQuietly(1000L);
                }
            }
        }
    }

    /**
     * 拉取一批新消息并转发至 RabbitMQ，Confirm + Return 校验通过后才 XACK
     */
    public int pollAndRelayOnce() {
        StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
        List<MapRecord<String, Object, Object>> records = streamOps.read(
                Consumer.from(COUPON_EVENT_GROUP, consumerName),
                StreamReadOptions.empty()
                        .count(properties.getBatchSize())
                        .block(Duration.ofMillis(properties.getBlockMillis())),
                StreamOffset.create(COUPON_EVENT_STREAM_KEY, ReadOffset.lastConsumed())
        );
        if (CollUtils.isEmpty(records)) {
            return 0;
        }
        int ackCount = 0;
        for (MapRecord<String, Object, Object> record : records) {
            if (processRecord(record)) {
                ackCount++;
            }
        }
        return ackCount;
    }

    private void safeReclaimPending() {
        if (!running.get()) {
            return;
        }
        try {
            reclaimPendingMessages();
        } catch (Exception e) {
            log.error("PEL 超时消息重领任务异常", e);
        }
    }

    /**
     * 扫描 PEL：超过 maxRetry 的转入死信 Stream 并告警，其余超时消息通过 XAUTOCLAIM 认领重发
     */
    public void reclaimPendingMessages() {
        StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
        PendingMessages pendingMessages = streamOps.pending(
                COUPON_EVENT_STREAM_KEY,
                COUPON_EVENT_GROUP,
                Range.unbounded(),
                properties.getBatchSize()
        );
        if (pendingMessages == null || pendingMessages.isEmpty()) {
            return;
        }

        // 1. 先处理超过最大重试次数的消息，防止无限重试卡死 PEL
        for (PendingMessage pm : pendingMessages) {
            if (!running.get()) {
                return;
            }
            if (pm.getElapsedTimeSinceLastDelivery().toMillis() < properties.getClaimIdleMillis()) {
                continue;
            }
            if (pm.getTotalDeliveryCount() >= properties.getMaxRetry()) {
                handleExceededRetry(pm);
            }
        }

        if (!running.get()) {
            return;
        }

        // 2. 使用 XAUTOCLAIM 认领仍未超过最大重试次数的超时 Pending 消息并重发
        List<MapRecord<String, Object, Object>> claimedRecords = autoClaimPendingRecords();
        if (CollUtils.isEmpty(claimedRecords)) {
            return;
        }
        for (MapRecord<String, Object, Object> record : claimedRecords) {
            if (!running.get()) {
                return;
            }
            processRecord(record);
        }
    }

    @SuppressWarnings("unchecked")
    private List<MapRecord<String, Object, Object>> autoClaimPendingRecords() {
        return redisTemplate.execute((RedisCallback<List<MapRecord<String, Object, Object>>>) connection -> {
            Object raw = connection.execute(
                    "XAUTOCLAIM",
                    COUPON_EVENT_STREAM_KEY.getBytes(StandardCharsets.UTF_8),
                    COUPON_EVENT_GROUP.getBytes(StandardCharsets.UTF_8),
                    consumerName.getBytes(StandardCharsets.UTF_8),
                    String.valueOf(properties.getClaimIdleMillis()).getBytes(StandardCharsets.UTF_8),
                    "0-0".getBytes(StandardCharsets.UTF_8),
                    "COUNT".getBytes(StandardCharsets.UTF_8),
                    String.valueOf(properties.getBatchSize()).getBytes(StandardCharsets.UTF_8)
            );
            return parseAutoClaimResult(raw);
        });
    }

    @SuppressWarnings("unchecked")
    private List<MapRecord<String, Object, Object>> parseAutoClaimResult(Object raw) {
        if (!(raw instanceof List<?> outer) || outer.size() < 2) {
            return List.of();
        }
        Object entriesObj = outer.get(1);
        if (!(entriesObj instanceof List<?> entries) || entries.isEmpty()) {
            return List.of();
        }
        List<MapRecord<String, Object, Object>> result = new java.util.ArrayList<>(entries.size());
        for (Object entryObj : entries) {
            if (!(entryObj instanceof List<?> entry) || entry.size() < 2) {
                continue;
            }
            String recordIdStr = toUtf8String(entry.get(0));
            Object kvObj = entry.get(1);
            if (recordIdStr == null || !(kvObj instanceof List<?> kvList)) {
                continue;
            }
            Map<Object, Object> body = new HashMap<>();
            for (int i = 0; i + 1 < kvList.size(); i += 2) {
                String k = toUtf8String(kvList.get(i));
                String v = toUtf8String(kvList.get(i + 1));
                if (k != null && v != null) {
                    body.put(k, v);
                }
            }
            result.add(MapRecord.create(COUPON_EVENT_STREAM_KEY, body).withId(RecordId.of(recordIdStr)));
        }
        return result;
    }

    private String toUtf8String(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return obj.toString();
    }

    private void handleExceededRetry(PendingMessage pm) {
        StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
        String idVal = pm.getIdAsString();
        List<MapRecord<String, Object, Object>> records = streamOps.range(
                COUPON_EVENT_STREAM_KEY,
                Range.closed(idVal, idVal)
        );
        Map<String, String> dlqBody = new HashMap<>();
        dlqBody.put("originalStream", COUPON_EVENT_STREAM_KEY);
        dlqBody.put("originalId", idVal);
        dlqBody.put("deliveryCount", String.valueOf(pm.getTotalDeliveryCount()));
        dlqBody.put("reason", "EXCEEDED_MAX_RETRY");
        if (!CollUtils.isEmpty(records)) {
            records.get(0).getValue().forEach((k, v) -> dlqBody.put(String.valueOf(k), String.valueOf(v)));
        }
        // 保留失败记录到死信 Stream，并发出错误告警，再 XACK 原消息避免阻塞 PEL
        streamOps.add(COUPON_EVENT_DLQ_STREAM_KEY, dlqBody);
        streamOps.acknowledge(COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP, pm.getId());
        log.error("[COUPON-RELAY-ALERT] 消息超过最大重试次数({})已转入死信Stream({}), recordId={}, payload={}",
                properties.getMaxRetry(), COUPON_EVENT_DLQ_STREAM_KEY, idVal, dlqBody);
    }

    /**
     * 处理单条 Stream 记录：反序列化 -> 发送 MQ 并校验 Confirm/Return -> 成功则 XACK
     */
    public boolean processRecord(MapRecord<String, Object, Object> record) {
        if (record == null) {
            return false;
        }
        UserCouponDTO dto;
        try {
            dto = parseRecord(record);
        } catch (Exception e) {
            log.error("[COUPON-RELAY-ALERT] Stream 消息格式异常，转入死信 Stream，recordId={}, value={}",
                    record.getId(), record.getValue(), e);
            Map<String, String> dlqBody = new HashMap<>();
            dlqBody.put("originalStream", COUPON_EVENT_STREAM_KEY);
            dlqBody.put("originalId", record.getId().getValue());
            dlqBody.put("reason", "INVALID_PAYLOAD: " + e.getMessage());
            record.getValue().forEach((k, v) -> dlqBody.put(String.valueOf(k), String.valueOf(v)));
            redisTemplate.opsForStream().add(COUPON_EVENT_DLQ_STREAM_KEY, dlqBody);
            redisTemplate.opsForStream().acknowledge(COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP, record.getId());
            return false;
        }

        boolean sent = sendToMqWithConfirm(dto);
        if (sent) {
            redisTemplate.opsForStream().acknowledge(COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP, record.getId());
            return true;
        }
        return false;
    }

    private UserCouponDTO parseRecord(MapRecord<String, Object, Object> record) {
        Map<Object, Object> value = record.getValue();
        Long eventId = NumberUtils.parseLong(String.valueOf(value.get("eventId")));
        Long userId = NumberUtils.parseLong(String.valueOf(value.get("userId")));
        Long couponId = NumberUtils.parseLong(String.valueOf(value.get("couponId")));
        Object serialObj = value.get("serialNum");
        Integer serialNum = serialObj == null ? null : NumberUtils.parseInt(String.valueOf(serialObj));
        return UserCouponDTO.builder()
                .eventId(eventId)
                .userId(userId)
                .couponId(couponId)
                .serialNum(serialNum)
                .build();
    }

    /**
     * 发送至 RabbitMQ 并同步等待 Publisher Confirm + Return 检查
     */
    public boolean sendToMqWithConfirm(UserCouponDTO dto) {
        try {
            CorrelationData correlationData = new CorrelationData(String.valueOf(dto.getEventId()));
            rabbitTemplate.convertAndSend(
                    MqConstants.Exchange.PROMOTION_EXCHANGE,
                    MqConstants.Key.COUPON_RECEIVE,
                    dto,
                    idMessageProcessor,
                    correlationData
            );
            CorrelationData.Confirm confirm = correlationData.getFuture()
                    .get(properties.getConfirmTimeoutMillis(), TimeUnit.MILLISECONDS);
            if (confirm == null || !confirm.isAck()) {
                log.warn("RabbitMQ Publisher Confirm 失败(NACK), eventId={}, reason={}",
                        dto.getEventId(), confirm == null ? "null" : confirm.getReason());
                return false;
            }
            if (correlationData.getReturned() != null) {
                log.warn("RabbitMQ 消息路由失败(Returned), eventId={}, replyText={}",
                        dto.getEventId(), correlationData.getReturned().getReplyText());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("发送优惠券 MQ 消息失败或 Confirm 超时, eventId={}, error={}", dto.getEventId(), e.getMessage());
            return false;
        }
    }

    private void safeTrimStream() {
        if (!running.get()) {
            return;
        }
        try {
            trimStreamSafely();
        } catch (Exception e) {
            log.warn("Redis Stream 安全修剪异常: {}", e.getMessage());
        }
    }

    /**
     * 安全修剪 Stream：存在未 ACK 消息时只修剪到最小 Pending ID 之前，绝不误删未 ACK 消息
     */
    public void trimStreamSafely() {
        StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
        PendingMessagesSummary summary = streamOps.pending(COUPON_EVENT_STREAM_KEY, COUPON_EVENT_GROUP);
        if (summary == null || summary.getTotalPendingMessages() == 0) {
            streamOps.trim(COUPON_EVENT_STREAM_KEY, properties.getStreamMaxLen(), true);
            return;
        }
        String minPendingId = summary.minMessageId();
        if (minPendingId != null && !minPendingId.isEmpty()) {
            redisTemplate.execute((RedisCallback<Object>) (RedisConnection connection) -> {
                connection.execute(
                        "XTRIM",
                        COUPON_EVENT_STREAM_KEY.getBytes(StandardCharsets.UTF_8),
                        "MINID".getBytes(StandardCharsets.UTF_8),
                        "~".getBytes(StandardCharsets.UTF_8),
                        minPendingId.getBytes(StandardCharsets.UTF_8)
                );
                return null;
            });
        }
    }

    private void awaitTermination(ExecutorService executor, String name) {
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("{} 未在 10s 内优雅退出，执行强制关闭", name);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
