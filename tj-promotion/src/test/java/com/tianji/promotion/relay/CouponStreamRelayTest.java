package com.tianji.promotion.relay;

import com.tianji.promotion.config.CouponRelayProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_DLQ_STREAM_KEY;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_GROUP;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_STREAM_KEY;
import static org.junit.jupiter.api.Assertions.*;

class CouponStreamRelayTest {

    private final List<RecordId> ackedIds = new ArrayList<>();
    private final List<String> dlqAddedStreams = new ArrayList<>();
    private final AtomicInteger trimMaxLenCalls = new AtomicInteger(0);
    private final AtomicInteger redisExecuteCalls = new AtomicInteger(0);

    private List<MapRecord<String, Object, Object>> readResult = List.of();
    private PendingMessages pendingMessagesResult = new PendingMessages(COUPON_EVENT_GROUP, List.of());
    private PendingMessagesSummary pendingSummaryResult;
    private List<MapRecord<String, Object, Object>> rangeResult = List.of();

    private enum SendMode { ACK, NACK, RETURNED }
    private SendMode sendMode = SendMode.ACK;

    private CouponRelayProperties properties;
    private CouponStreamRelay relay;

    @BeforeEach
    void setUp() {
        ackedIds.clear();
        dlqAddedStreams.clear();
        trimMaxLenCalls.set(0);
        redisExecuteCalls.set(0);
        readResult = List.of();
        pendingMessagesResult = new PendingMessages(COUPON_EVENT_GROUP, List.of());
        pendingSummaryResult = null;
        rangeResult = List.of();
        sendMode = SendMode.ACK;

        properties = new CouponRelayProperties();
        properties.setMaxRetry(5L);
        properties.setClaimIdleMillis(30000L);
        properties.setConfirmTimeoutMillis(1000L);

        @SuppressWarnings("unchecked")
        StreamOperations<String, Object, Object> streamOps = (StreamOperations<String, Object, Object>) Proxy.newProxyInstance(
                StreamOperations.class.getClassLoader(),
                new Class<?>[]{StreamOperations.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "read":
                            return readResult;
                        case "acknowledge":
                            if (args.length >= 3 && args[2] instanceof RecordId rid) {
                                ackedIds.add(rid);
                            } else if (args.length >= 3 && args[2] instanceof RecordId[] rids) {
                                ackedIds.addAll(List.of(rids));
                            }
                            return 1L;
                        case "pending":
                            if (args.length == 2) {
                                return pendingSummaryResult;
                            }
                            return pendingMessagesResult;
                        case "range":
                            return rangeResult;
                        case "add":
                            dlqAddedStreams.add(String.valueOf(args[0]));
                            return RecordId.of("1700000000999-0");
                        case "trim":
                            trimMaxLenCalls.incrementAndGet();
                            return 0L;
                        default:
                            return null;
                    }
                }
        );

        StringRedisTemplate redisTemplate = new StringRedisTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <HK, HV> StreamOperations<String, HK, HV> opsForStream() {
                return (StreamOperations<String, HK, HV>) streamOps;
            }

            @Override
            public <T> T execute(RedisCallback<T> action) {
                redisExecuteCalls.incrementAndGet();
                return null;
            }
        };

        RabbitTemplate rabbitTemplate = new RabbitTemplate() {
            @Override
            public void convertAndSend(String exchange, String routingKey, Object object,
                                       MessagePostProcessor messagePostProcessor,
                                       CorrelationData correlationData) throws AmqpException {
                if (sendMode == SendMode.ACK) {
                    correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
                } else if (sendMode == SendMode.NACK) {
                    correlationData.getFuture().complete(new CorrelationData.Confirm(false, "broker nack"));
                } else if (sendMode == SendMode.RETURNED) {
                    correlationData.setReturned(new ReturnedMessage(
                            new Message(new byte[0], new MessageProperties()), 312, "NO_ROUTE", exchange, routingKey));
                    correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
                }
            }
        };

        relay = new CouponStreamRelay(redisTemplate, rabbitTemplate, properties);
    }

    @Test
    void processRecord_shouldAckWhenConfirmTrueAndNotReturned() {
        sendMode = SendMode.ACK;
        MapRecord<String, Object, Object> record = MapRecord.create(
                COUPON_EVENT_STREAM_KEY,
                Map.<Object, Object>of("eventId", "10001", "userId", "1", "couponId", "2")
        ).withId(RecordId.of("1700000000000-0"));

        boolean acked = relay.processRecord(record);

        assertTrue(acked);
        assertEquals(List.of(RecordId.of("1700000000000-0")), ackedIds);
    }

    @Test
    void processRecord_shouldNotAckWhenConfirmIsNack() {
        sendMode = SendMode.NACK;
        MapRecord<String, Object, Object> record = MapRecord.create(
                COUPON_EVENT_STREAM_KEY,
                Map.<Object, Object>of("eventId", "10002", "userId", "1", "couponId", "2")
        ).withId(RecordId.of("1700000000001-0"));

        boolean acked = relay.processRecord(record);

        assertFalse(acked);
        assertTrue(ackedIds.isEmpty());
    }

    @Test
    void processRecord_shouldNotAckWhenMessageReturned() {
        sendMode = SendMode.RETURNED;
        MapRecord<String, Object, Object> record = MapRecord.create(
                COUPON_EVENT_STREAM_KEY,
                Map.<Object, Object>of("eventId", "10003", "userId", "1", "couponId", "2")
        ).withId(RecordId.of("1700000000002-0"));

        boolean acked = relay.processRecord(record);

        assertFalse(acked);
        assertTrue(ackedIds.isEmpty());
    }

    @Test
    void pollAndRelayOnce_shouldReadAndAckSuccessMessages() {
        sendMode = SendMode.ACK;
        MapRecord<String, Object, Object> record = MapRecord.create(
                COUPON_EVENT_STREAM_KEY,
                Map.<Object, Object>of("eventId", "10004", "userId", "1", "couponId", "2")
        ).withId(RecordId.of("1700000000003-0"));
        readResult = List.of(record);

        int count = relay.pollAndRelayOnce();

        assertEquals(1, count);
        assertEquals(List.of(RecordId.of("1700000000003-0")), ackedIds);
    }

    @Test
    void trimStreamSafely_shouldUseMinIdWhenPendingExists() {
        pendingSummaryResult = new PendingMessagesSummary(
                COUPON_EVENT_GROUP, 2L,
                Range.closed("1700000000000-0", "1700000000001-0"),
                Map.of("relay-1", 2L)
        );

        relay.trimStreamSafely();

        assertEquals(0, trimMaxLenCalls.get());
        assertEquals(1, redisExecuteCalls.get());
    }

    @Test
    void trimStreamSafely_shouldTrimMaxLenWhenNoPending() {
        pendingSummaryResult = new PendingMessagesSummary(
                COUPON_EVENT_GROUP, 0L,
                Range.unbounded(),
                Map.of()
        );

        relay.trimStreamSafely();

        assertEquals(1, trimMaxLenCalls.get());
        assertEquals(0, redisExecuteCalls.get());
    }

    @Test
    void reclaimPendingMessages_shouldMoveExceededRetryToDlqAndAck() throws Exception {
        Field runningField = CouponStreamRelay.class.getDeclaredField("running");
        runningField.setAccessible(true);
        ((AtomicBoolean) runningField.get(relay)).set(true);

        RecordId dlqRecordId = RecordId.of("1700000000010-0");
        PendingMessage exceededPm = new PendingMessage(
                dlqRecordId,
                Consumer.from(COUPON_EVENT_GROUP, "dead-consumer"),
                Duration.ofMillis(40000),
                5L
        );
        pendingMessagesResult = new PendingMessages(COUPON_EVENT_GROUP, List.of(exceededPm));
        rangeResult = List.of(MapRecord.create(
                COUPON_EVENT_STREAM_KEY,
                Map.<Object, Object>of("eventId", "10005", "userId", "1", "couponId", "2")
        ).withId(dlqRecordId));

        relay.reclaimPendingMessages();

        assertEquals(List.of(COUPON_EVENT_DLQ_STREAM_KEY), dlqAddedStreams);
        assertEquals(List.of(dlqRecordId), ackedIds);
    }
}
