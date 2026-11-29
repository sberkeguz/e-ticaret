package com.sarikaya.e_ticaret.order.service;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.shipment.exception.ConflictException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * K1: "ödeme kaydı olmadan PREPARING sipariş üretecek yol kalmamalı". AdminOrderStatusService,
 * eski POST /api/orders siparişleri için "ödeme kaydı yoksa serbest" istisnasını hâlâ taşıyor.
 * Bu istisna, sipariş henüz ödenmemiş bir durumdayken (PAYMENT_PENDING / PAYMENT_REVIEW /
 * PAYMENT_EXPIRED; yeni varsayılan da PAYMENT_PENDING) adminin onu PREPARING/SHIPPED/DELIVERED yapmasına izin veriyor.
 */
class AdminOrderStatusWithoutPaymentTest {

    private final OrderService orderService = mock(OrderService.class);
    private final OrderRepository orderRepository = mock(OrderRepository.class);
    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final AdminOrderStatusService service = new AdminOrderStatusService(
            orderService, mock(PaymentService.class), orderRepository, paymentRepository,
            mock(com.sarikaya.e_ticaret.shipment.repository.OrderShipmentRepository.class));

    /** KIRMIZI: ödenmemiş durumdaki, ödeme kaydı olmayan sipariş admin eliyle "satılmış" duruma geçebiliyor. */
    @ParameterizedTest(name = "{0} -> {1} reddedilmeli")
    @CsvSource({
            "PAYMENT_PENDING, PREPARING",
            "PAYMENT_REVIEW,  PREPARING",
            "PAYMENT_EXPIRED, PREPARING",
    })
    void unpaidOrderWithoutPaymentRecordCannotBecomeSold(OrderStatus current, String requested) {
        givenOrderWithoutPayment(current);

        assertThrows(BadRequestException.class, () -> service.changeStatus(10L, requested, "1.2.3.4"));

        verify(orderService, never()).updateStatus(any(), any());
    }

    /** SHIPPED/DELIVERED'a elle geçiş ödeme durumuna bakılmadan 409 STATUS_SET_BY_CARGO ile reddedilir. */
    @ParameterizedTest(name = "{0} -> {1} kargo kuralıyla reddedilmeli")
    @CsvSource({
            "PAYMENT_PENDING, SHIPPED",
            "PAYMENT_EXPIRED, DELIVERED",
            "PREPARING,       SHIPPED",
            "SHIPPED,         DELIVERED",
    })
    void cargoStatusesCannotBeSetByHandWithoutPaymentRecord(OrderStatus current, String requested) {
        givenOrderWithoutPayment(current);

        ConflictException error = assertThrows(ConflictException.class,
                () -> service.changeStatus(10L, requested, "1.2.3.4"));

        assertEquals("STATUS_SET_BY_CARGO", error.getCode());
        verify(orderService, never()).updateStatus(any(), any());
    }

    /** Kargodan gelmiş (SHIPPED/DELIVERED) eski sipariş SOLD istisnasıyla PREPARING'e geri alınamaz. */
    @ParameterizedTest(name = "eski {0} siparişi PREPARING'e geri alınamaz")
    @CsvSource({"SHIPPED", "DELIVERED"})
    void legacyCargoStatusCannotBeMovedBackToPreparing(OrderStatus current) {
        givenOrderWithoutPayment(current);

        ConflictException error = assertThrows(ConflictException.class,
                () -> service.changeStatus(10L, "PREPARING", "1.2.3.4"));

        assertEquals("STATUS_SET_BY_CARGO", error.getCode());
        verify(orderService, never()).updateStatus(any(), any());
    }

    /** Yeşil koruma: eski POST ucuyla açılmış (ödeme kaydı yok, zaten satılmış) sipariş PREPARING seçilebilir. */
    @Test
    void legacySoldOrderWithoutPaymentRecordCanStillBePrepared() {
        givenOrderWithoutPayment(OrderStatus.PREPARING);

        service.changeStatus(10L, "PREPARING", "1.2.3.4");

        verify(orderService).updateStatus(10L, OrderStatus.PREPARING);
    }

    private void givenOrderWithoutPayment(OrderStatus status) {
        Order order = new Order();
        order.setId(10L);
        order.setStatus(status);
        when(orderRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(order));
        when(paymentRepository.findByOrderIdForUpdate(10L)).thenReturn(Optional.empty());
    }
}
