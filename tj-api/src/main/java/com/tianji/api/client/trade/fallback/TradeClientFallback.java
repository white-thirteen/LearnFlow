package com.tianji.api.client.trade.fallback;

import com.tianji.api.client.trade.TradeClient;
import com.tianji.api.dto.course.CoursePurchaseInfoDTO;
import com.tianji.api.dto.trade.OrderConfirmVO;
import com.tianji.api.dto.trade.RefundContextDTO;
import com.tianji.common.exceptions.CommonException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
public class TradeClientFallback implements FallbackFactory<TradeClient> {

    @Override
    public TradeClient create(Throwable cause) {
        log.error("查询交易服务异常", cause);
        return new TradeClient() {

            @Override
            public RefundContextDTO getRefundContext(Long id) {
                throw new CommonException(503, "退款订单查询暂不可用", cause);
            }

            @Override
            public Map<Long, Integer> countEnrollNumOfCourse(List<Long> courseIdList) {
                return new HashMap<>();
            }

            @Override
            public Map<Long, Integer> countEnrollCourseOfStudent(List<Long> studentIds) {
                return new HashMap<>();
            }

            @Override
            public Boolean checkMyLesson(Long id) {
                return false;
            }

            @Override
            public CoursePurchaseInfoDTO getPurchaseInfoOfCourse(Long courseId) {
                return new CoursePurchaseInfoDTO();
            }

            @Override
            public OrderConfirmVO prePlaceOrder(List<Long> courseIds) {
                return new OrderConfirmVO();
            }
        };
    }
}
