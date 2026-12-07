package com.tianji.trade.service;

import com.tianji.api.dto.trade.RefundContextDTO;
import com.tianji.common.exceptions.BadRequestException;
import com.tianji.common.exceptions.ForbiddenException;
import com.tianji.common.exceptions.UnauthorizedException;
import com.tianji.common.utils.UserContext;
import com.tianji.trade.constants.OrderStatus;
import com.tianji.trade.constants.RefundStatus;
import com.tianji.trade.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RefundContextService {
    private final IOrderDetailService details;
    private final OrderMapper orders;
    private final IRefundApplyService refunds;

    @Transactional(readOnly = true)
    public RefundContextDTO query(Long id) {
        Long userId = UserContext.getUser();
        if (userId == null) throw new UnauthorizedException("请先登录");
        var detail = details.getById(id);
        if (detail == null) throw new BadRequestException("订单明细不存在");
        // 后台恢复使用原发起人，审核人身份不能扩大订单访问范围。
        if (!userId.equals(detail.getUserId())) throw new ForbiddenException("无权访问该订单");
        var order = orders.selectById(detail.getOrderId());
        if (order == null || !userId.equals(order.getUserId())) throw new BadRequestException("订单不存在");
        var applies = refunds.queryByDetailId(id);
        var result = new RefundContextDTO();
        result.setOrderDetailId(id);
        result.setOrderId(order.getId());
        result.setUserId(userId);
        result.setCourseId(detail.getCourseId());
        result.setCourseName(detail.getName());
        result.setPaidAmountFen(detail.getRealPayAmount());
        result.setOrderStatus(order.getStatus());
        result.setDetailStatus(detail.getStatus());
        result.setRefundStatus(detail.getRefundStatus());
        String reason = null;
        if (detail.getRealPayAmount() == null || detail.getRealPayAmount() <= 0) reason = "免费课程不能退款";
        else if (!(OrderStatus.PAYED.equalsValue(order.getStatus()) || OrderStatus.REFUNDED.equalsValue(order.getStatus()))
                || !(OrderStatus.PAYED.equalsValue(detail.getStatus()) || OrderStatus.REFUNDED.equalsValue(detail.getStatus()))) reason = "订单状态不支持预退款";
        else if (RefundStatus.SUCCESS.equalsValue(detail.getRefundStatus())) reason = "该订单已退款";
        else if (applies != null && !applies.isEmpty() && RefundStatus.inProgress(applies.get(0).getStatus())) reason = "已有进行中的退款申请";
        else if (applies != null && applies.size() >= 2) reason = "退款申请次数已达上限";
        result.setEligible(reason == null);
        result.setReason(reason);
        result.setBusinessVersion(id + ":" + detail.getUpdateTime() + ":" + order.getUpdateTime()
                + ":" + detail.getRealPayAmount() + ":" + order.getStatus() + ":" + detail.getStatus()
                + ":" + detail.getRefundStatus() + ":" + (applies == null ? 0 : applies.size()));
        return result;
    }
}
