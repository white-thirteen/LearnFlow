package com.tianji.trade.service;

import com.tianji.common.exceptions.ForbiddenException;
import com.tianji.common.exceptions.UnauthorizedException;
import com.tianji.common.utils.UserContext;
import com.tianji.trade.domain.po.Order;
import com.tianji.trade.domain.po.OrderDetail;
import com.tianji.trade.domain.po.RefundApply;
import com.tianji.trade.mapper.OrderMapper;
import org.junit.jupiter.api.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RefundContextServiceTest {
    IOrderDetailService details;
    OrderMapper orders;
    IRefundApplyService refunds;
    RefundContextService service;
    OrderDetail detail;
    Order order;

    @BeforeEach void setup() {
        details = mock(IOrderDetailService.class);
        orders = mock(OrderMapper.class);
        refunds = mock(IRefundApplyService.class);
        service = new RefundContextService(details, orders, refunds);
        detail = new OrderDetail().setId(9001L).setOrderId(9000L).setUserId(7L).setCourseId(101L)
                .setName("Java入门").setPrice(19900).setRealPayAmount(9900).setStatus(2);
        order = new Order().setId(9000L).setUserId(7L).setStatus(2);
        when(details.getById(9001L)).thenReturn(detail);
        when(orders.selectById(9000L)).thenReturn(order);
        when(refunds.queryByDetailId(9001L)).thenReturn(List.of());
        UserContext.setUser(7L);
    }

    @AfterEach void clear() { UserContext.removeUser(); }

    @Test void usesPaidAmountAndOnlyReadsBusinessData() {
        var result = service.query(9001L);
        assertTrue(result.isEligible());
        assertEquals(9900, result.getPaidAmountFen());
        assertEquals(7L, result.getUserId());
        verify(details).getById(9001L);
        verify(orders).selectById(9000L);
        verify(refunds).queryByDetailId(9001L);
        verifyNoMoreInteractions(details, orders, refunds);
    }

    @Test void ownerCheckAppliesEvenToStaffRequests() {
        UserContext.setUser(98L);
        assertThrows(ForbiddenException.class, () -> service.query(9001L));
        verifyNoInteractions(orders, refunds);
    }

    @Test void missingIdentityFailsBeforeBusinessQuery() {
        UserContext.removeUser();
        assertThrows(UnauthorizedException.class, () -> service.query(9001L));
        verifyNoInteractions(details, orders, refunds);
    }

    @Test void rejectsFreeUnpaidAndAlreadyRefundingOrders() {
        detail.setRealPayAmount(0);
        assertFalse(service.query(9001L).isEligible());
        detail.setRealPayAmount(9900);
        order.setStatus(1);
        assertFalse(service.query(9001L).isEligible());
        order.setStatus(2);
        var apply = new RefundApply();
        apply.setStatus(1);
        when(refunds.queryByDetailId(9001L)).thenReturn(List.of(apply));
        assertFalse(service.query(9001L).isEligible());
    }
}
