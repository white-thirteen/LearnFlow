package com.tianji.aigc.loop.gateway;

import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.api.client.trade.TradeClient;
import com.tianji.api.dto.trade.RefundContextDTO;
import com.tianji.common.utils.UserContext;
import lombok.RequiredArgsConstructor;

import java.util.Objects;

@RequiredArgsConstructor
public class RefundBusinessGateway {
    private final TradeClient trade;

    /**
     * 以任务发起人的身份查询交易服务，取得订单归属、资格、实付金额和业务版本等可信依据。
     * 启动、审核前及草稿执行前都会调用；这是后端只读查询，不增加一个模型工具。
     */
    public RefundContextDTO context(Long userId, Long orderDetailId) {
        Long previous = UserContext.getUser();
        UserContext.setUser(userId);
        try {
            var value = trade.getRefundContext(orderDetailId);
            if (value == null || !Objects.equals(value.getUserId(), userId)
                    || !Objects.equals(value.getOrderDetailId(), orderDetailId)
                    || value.getCourseId() == null || value.getBusinessVersion() == null)
                throw new LoopException(503, "订单服务返回了无效的退款依据");
            return value;
        } finally {
            // 身份只在本次远程查询期间生效，结束时还原，保证后台线程复用时用户隔离。
            if (previous == null) UserContext.removeUser(); else UserContext.setUser(previous);
        }
    }
}
