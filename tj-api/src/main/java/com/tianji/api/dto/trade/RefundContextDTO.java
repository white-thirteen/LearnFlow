package com.tianji.api.dto.trade;

import lombok.Data;

/** 只读预退款依据，金额单位为分；不创建真实退款申请。 */
@Data
public class RefundContextDTO {
    private Long orderDetailId;
    private Long orderId;
    private Long userId;
    private Long courseId;
    private String courseName;
    private Integer paidAmountFen;
    private Integer orderStatus;
    private Integer detailStatus;
    private Integer refundStatus;
    private boolean eligible;
    private String reason;
    private String businessVersion;
}
