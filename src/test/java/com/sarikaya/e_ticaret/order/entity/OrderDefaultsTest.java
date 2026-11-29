package com.sarikaya.e_ticaret.order.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrderDefaultsTest {
    @Test
    void newOrderStartsAsPaymentPending() {
        // Ödemesi alınmamış bir sipariş hiçbir zaman "hazırlanıyor" olarak doğmamalı.
        assertEquals(OrderStatus.PAYMENT_PENDING, new Order().getStatus());
    }
}
