package com.tianji.promotion.service.impl;

import com.tianji.common.exceptions.BizIllegalException;
import com.tianji.common.utils.UserContext;
import com.tianji.promotion.constants.PromotionConstants;
import com.tianji.promotion.domain.dto.UserCouponDTO;
import com.tianji.promotion.domain.po.Coupon;
import com.tianji.promotion.domain.po.UserCoupon;
import com.tianji.promotion.mapper.CouponMapper;
import com.tianji.promotion.mapper.MqInboxMapper;
import com.tianji.promotion.mapper.UserCouponMapper;
import com.tianji.promotion.service.IExchangeCodeService;
import com.tianji.promotion.utils.CodeUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.tianji.promotion.constants.PromotionConstants.COUPON_CODE_MAP_KEY;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_EVENT_STREAM_KEY;
import static com.tianji.promotion.constants.PromotionConstants.COUPON_RANGE_KEY;
import static org.junit.jupiter.api.Assertions.*;

class UserCouponServiceImplTest {

    private final Set<Long> inboxEvents = new HashSet<>();
    private final AtomicInteger incrIssueNumCount = new AtomicInteger(0);
    private final AtomicInteger userCouponInsertCount = new AtomicInteger(0);
    private final AtomicReference<Object> luaReturn = new AtomicReference<>(0L);
    private final List<String> capturedKeys = new ArrayList<>();
    private final List<Object> capturedArgs = new ArrayList<>();
    private boolean incrIssueShouldSucceed = true;

    private UserCouponServiceImpl userCouponService;

    @BeforeEach
    void setUp() {
        UserContext.setUser(1001L);
        inboxEvents.clear();
        incrIssueNumCount.set(0);
        userCouponInsertCount.set(0);
        capturedKeys.clear();
        capturedArgs.clear();
        incrIssueShouldSucceed = true;

        CouponMapper couponMapper = (CouponMapper) Proxy.newProxyInstance(
                CouponMapper.class.getClassLoader(),
                new Class<?>[]{CouponMapper.class},
                (proxy, method, args) -> {
                    if ("selectById".equals(method.getName())) {
                        Coupon c = new Coupon();
                        c.setId((Long) args[0]);
                        c.setTermDays(7);
                        return c;
                    }
                    if ("incrIssueNum".equals(method.getName())) {
                        incrIssueNumCount.incrementAndGet();
                        return incrIssueShouldSucceed ? 1 : 0;
                    }
                    return null;
                }
        );

        MqInboxMapper mqInboxMapper = (MqInboxMapper) Proxy.newProxyInstance(
                MqInboxMapper.class.getClassLoader(),
                new Class<?>[]{MqInboxMapper.class},
                (proxy, method, args) -> {
                    if ("insertIgnore".equals(method.getName())) {
                        Long eventId = (Long) args[0];
                        return inboxEvents.add(eventId) ? 1 : 0;
                    }
                    return 0;
                }
        );

        UserCouponMapper userCouponMapper = (UserCouponMapper) Proxy.newProxyInstance(
                UserCouponMapper.class.getClassLoader(),
                new Class<?>[]{UserCouponMapper.class},
                (proxy, method, args) -> {
                    if ("insert".equals(method.getName())) {
                        userCouponInsertCount.incrementAndGet();
                        return 1;
                    }
                    return null;
                }
        );

        IExchangeCodeService codeService = (IExchangeCodeService) Proxy.newProxyInstance(
                IExchangeCodeService.class.getClassLoader(),
                new Class<?>[]{IExchangeCodeService.class},
                (proxy, method, args) -> null
        );

        StringRedisTemplate redisTemplate = new StringRedisTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                capturedKeys.clear();
                capturedKeys.addAll(keys);
                capturedArgs.clear();
                capturedArgs.addAll(Arrays.asList(args));
                return (T) luaReturn.get();
            }
        };

        userCouponService = new UserCouponServiceImpl(couponMapper, codeService, redisTemplate, mqInboxMapper);
        ReflectionTestUtils.setField(userCouponService, "baseMapper", userCouponMapper);
    }

    @AfterEach
    void tearDown() {
        UserContext.removeUser();
    }

    @Test
    void receiveCoupon_shouldPassStreamKeyAndEventIdToLua() {
        luaReturn.set(0L);

        userCouponService.receiveCoupon(2001L);

        assertEquals(List.of(
                PromotionConstants.COUPON_CACHE_KEY_PREFIX + 2001L,
                PromotionConstants.USER_COUPON_CACHE_KEY_PREFIX + 2001L,
                COUPON_EVENT_STREAM_KEY
        ), capturedKeys);
        assertEquals(3, capturedArgs.size());
        assertEquals("1001", capturedArgs.get(0));
        assertEquals("2001", capturedArgs.get(1));
        assertTrue(Long.parseLong(capturedArgs.get(2).toString()) > 0);
    }

    @Test
    void receiveCoupon_shouldKeepOriginalExceptionSemantics() {
        luaReturn.set(2L);

        BizIllegalException ex = assertThrows(BizIllegalException.class, () -> userCouponService.receiveCoupon(2001L));
        assertEquals(PromotionConstants.RECEIVE_COUPON_ERROR_MSG[1], ex.getMessage());
    }

    @Test
    void exchangeCoupon_shouldPassStreamKeyAndEventIdToLua() {
        String code = CodeUtil.generateCode(12345L, 10L);
        luaReturn.set("2001");

        userCouponService.exchangeCoupon(code);

        assertEquals(List.of(COUPON_CODE_MAP_KEY, COUPON_RANGE_KEY, COUPON_EVENT_STREAM_KEY), capturedKeys);
        assertEquals(4, capturedArgs.size());
        assertEquals("12345", capturedArgs.get(0));
        assertEquals("17345", capturedArgs.get(1));
        assertEquals("1001", capturedArgs.get(2));
        assertTrue(Long.parseLong(capturedArgs.get(3).toString()) > 0);
    }

    @Test
    void checkAndCreateUserCoupon_shouldBeIdempotentAcrossRepeatedCalls() {
        UserCouponDTO dto = UserCouponDTO.builder()
                .eventId(88888L)
                .userId(1001L)
                .couponId(2001L)
                .build();

        // 首次消费：成功发券
        userCouponService.checkAndCreateUserCoupon(dto);
        // 重复消费同一事件：幂等跳过
        userCouponService.checkAndCreateUserCoupon(dto);

        assertEquals(1, incrIssueNumCount.get());
        assertEquals(1, userCouponInsertCount.get());
    }

    @Test
    void checkAndCreateUserCoupon_shouldThrowWhenIncrIssueNumFails() {
        incrIssueShouldSucceed = false;
        UserCouponDTO dto = UserCouponDTO.builder()
                .eventId(77777L)
                .userId(1001L)
                .couponId(2001L)
                .build();

        assertThrows(BizIllegalException.class, () -> userCouponService.checkAndCreateUserCoupon(dto));
        assertEquals(0, userCouponInsertCount.get());
    }

    @Test
    void checkAndCreateUserCoupon_shouldThrowWhenEventIdMissing() {
        UserCouponDTO dto = UserCouponDTO.builder()
                .userId(1001L)
                .couponId(2001L)
                .build();

        assertThrows(BizIllegalException.class, () -> userCouponService.checkAndCreateUserCoupon(dto));
        assertEquals(0, incrIssueNumCount.get());
    }
}
